package io.horizontalsystems.ethereumkit.core

import io.horizontalsystems.ethereumkit.decorations.DecorationManager
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.FullRpcTransaction
import io.horizontalsystems.ethereumkit.models.FullTransaction
import io.horizontalsystems.ethereumkit.models.InternalTransaction
import io.horizontalsystems.ethereumkit.models.Transaction
import io.horizontalsystems.ethereumkit.models.TransactionData
import io.horizontalsystems.ethereumkit.models.TransactionReplacement
import io.horizontalsystems.ethereumkit.models.TransactionTag
import io.horizontalsystems.ethereumkit.models.mergedWith
import io.horizontalsystems.ethereumkit.models.transfers
import io.reactivex.BackpressureStrategy
import io.reactivex.Flowable
import io.reactivex.Single
import io.reactivex.subjects.PublishSubject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.rx2.rxSingle
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.math.BigInteger

class TransactionManager(
    private val address: Address,
    private val storage: ITransactionStorage,
    private val decorationManager: DecorationManager,
    private val blockchain: IBlockchain,
    private val provider: ITransactionProvider
) {

    private val handleMutex = Mutex()
    private val fullTransactionsSubject = PublishSubject.create<Pair<List<FullTransaction>, Boolean>>()
    private val fullTransactionsWithTagsSubject = PublishSubject.create<List<TransactionWithTags>>()

    val fullTransactionsAsync: Flowable<Pair<List<FullTransaction>, Boolean>> = fullTransactionsSubject.toFlowable(BackpressureStrategy.BUFFER)

    fun getFullTransactionsFlowable(tags: List<List<String>>): Flowable<List<FullTransaction>> {
        return fullTransactionsWithTagsSubject.toFlowable(BackpressureStrategy.BUFFER)
            .map { transactions ->
                transactions.mapNotNull { transactionWithTags ->
                    for (andTags in tags) {
                        if (transactionWithTags.tags.all { !andTags.contains(it) }) {
                            return@mapNotNull null
                        }
                    }
                    return@mapNotNull transactionWithTags.transaction
                }
            }
            .filter { it.isNotEmpty() }
    }

    fun getFullTransactionsAsync(
        tags: List<List<String>>,
        fromHash: ByteArray? = null,
        limit: Int? = null,
        sinceTimestamp: Long? = null,
        untilTimestamp: Long? = null
    ): Single<List<FullTransaction>> =
        rxSingle(rxIoDispatcher) {
            decorationManager.decorateTransactions(
                storage.getTransactionsBefore(tags, fromHash, limit, sinceTimestamp, untilTimestamp)
            )
        }

    suspend fun getOldestTransactionTimestamp(tags: List<List<String>>): Long? =
        storage.getOldestTransactionTimestamp(tags)

    suspend fun getPendingFullTransactions(tags: List<List<String>>): List<FullTransaction> =
        decorationManager.decorateTransactions(storage.getPendingTransactions(tags))

    suspend fun getFullTransactions(hashes: List<ByteArray>): List<FullTransaction> =
        decorationManager.decorateTransactions(storage.getTransactions(hashes))

    suspend fun getDistinctTokenContractAddresses(): List<String> {
        return storage.getDistinctTokenContractAddresses().map {
            it
                .replace("_outgoing", "")
                .replace("_incoming", "")
        }
    }

    private suspend fun storedByHash(transactions: List<Transaction>): Map<String, Transaction> =
        storage.getTransactions(hashes = transactions.map { it.hash }).associateBy { it.hashString }

    private suspend fun save(transactions: List<Transaction>) {
        val existingTransactions = storedByHash(transactions)

        storage.save(transactions.map { newTx -> existingTransactions[newTx.hashString]?.mergedWith(newTx) ?: newTx })
    }

    // Not cancellable: a disposed caller must not leave transactions saved without their tags.
    // Locked: save() reads, merges and replaces rows, so concurrent writers would overwrite each other's fields.
    suspend fun handle(
        transactions: List<Transaction>,
        initial: Boolean = false,
        internalTransactions: List<InternalTransaction> = emptyList()
    ): List<FullTransaction> =
        withContext(NonCancellable) { handleMutex.withLock { handleLocked(transactions, initial, internalTransactions) } }

    private suspend fun handleLocked(
        transactions: List<Transaction>,
        initial: Boolean,
        internalTransactions: List<InternalTransaction>
    ): List<FullTransaction> {
        if (transactions.isEmpty()) return listOf()

        save(transactions)
        val failedTransactions = failPendingTransactions()

        // Fetch merged transactions from storage to ensure complete data for decoration.
        // This fixes an issue where partial transactions (e.g., from Erc20TransactionSyncer with to=null)
        // would fail decoration even though storage had complete data.
        val allHashes = (transactions + failedTransactions).map { it.hash }
        val mergedTransactions = storage.getTransactions(allHashes)
        val fullTransactions = decorationManager.decorateTransactions(
            mergedTransactions,
            // The last duplicate wins, as it does in storage.
            (decorationManager.storedInternalTransactions(mergedTransactions) + internalTransactions).associateBy { it }.values.toList()
        )

        val transactionWithTags = mutableListOf<TransactionWithTags>()
        val allTags = mutableListOf<TransactionTag>()

        fullTransactions.forEach { fullTransaction ->
            val tags = fullTransaction.decoration.tags()

            allTags.addAll(fullTransaction.tagRows(tags))
            transactionWithTags.add(TransactionWithTags(fullTransaction, tags))
        }

        storage.saveTags(allTags)
        // Last: the stored internal transactions are the position of their loader.
        if (internalTransactions.isNotEmpty()) storage.saveInternalTransactions(internalTransactions)

        fullTransactionsSubject.onNext(Pair(fullTransactions, initial))
        fullTransactionsWithTagsSubject.onNext(transactionWithTags)

        return fullTransactions
    }

    /**
     * Rewrites stored transactions with what explorer lists say about them, one [TransactionReplacement] per hash.
     * Unlike [handle] it publishes nothing to the flowables.
     */
    internal suspend fun replace(replacements: List<TransactionReplacement>, eip20Storage: IEip20Storage) {
        replacements.chunked(REPLACE_BATCH).forEach { batch ->
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) { handleMutex.withLock { replaceLocked(batch, eip20Storage) } }
        }
    }

    // The events live in their own database, so a failure between the two steps is repaired by the next rescan.
    private suspend fun replaceLocked(replacements: List<TransactionReplacement>, eip20Storage: IEip20Storage) {
        val withEvents = replacements.filter { it.events != null }
        if (withEvents.isNotEmpty()) {
            eip20Storage.replaceEventsByHashes(withEvents.map { it.hash }, withEvents.flatMap { it.events.orEmpty() })
        }

        val hashes = replacements.map { it.hash }
        val existingTransactions = storedByHash(replacements.map { it.transaction })
        val transactions = replacements.map { it.appliedTo(existingTransactions[it.transaction.hashString]) }

        val storedInternals = storage.getInternalTransactionsByHashes(hashes)
        val changed = replacements.withChangedInternals(storedInternals)
        val changedHashes = changed.map { it.transaction.hashString }.toSet()
        val newInternals = changed.flatMap { it.internalTransactions.orEmpty() }.distinct()

        // Decorators read databases of their own, which Room on Android cannot do inside a transaction of this one.
        val fullTransactions = decorationManager.decorateTransactions(
            transactions,
            storedInternals.filter { it.hashString !in changedHashes } + newInternals
        )

        storage.inTransaction {
            storage.deleteInternalTransactions(changed.map { it.hash })
            storage.saveInternalTransactions(newInternals)
            storage.save(transactions)
            storage.deleteTags(hashes)
            storage.saveTags(fullTransactions.flatMap { it.tagRows(it.decoration.tags()) })
        }
    }

    // Explorers number traces differently: rewriting an unchanged set under new ids would make ordinary
    // sync add the same transfers of its checkpoint block once more.
    private fun List<TransactionReplacement>.withChangedInternals(stored: List<InternalTransaction>): List<TransactionReplacement> {
        val storedByHash = stored.groupBy { it.hashString }
        return filter {
            it.internalTransactions != null &&
                it.internalTransactions.transfers() != storedByHash[it.transaction.hashString].orEmpty().transfers()
        }
    }

    private fun FullTransaction.tagRows(names: List<String>) = names.map { TransactionTag(it, transaction.hash) }

    fun etherTransferTransactionData(address: Address, value: BigInteger): TransactionData {
        return TransactionData(address, value, byteArrayOf())
    }

    fun getFullTransactionSingle(hash: ByteArray): Single<FullTransaction> {
        val fullRpcTransactionSingle = blockchain.getTransaction(hash)
            .flatMap { transaction ->
                if (transaction.blockNumber != null) {
                    return@flatMap Single.zip(
                        blockchain.getTransactionReceipt(hash),
                        blockchain.getBlock(transaction.blockNumber),
                        provider.getInternalTransactionsAsync(hash)
                    ) { receipt, block, internalTransactions ->
                        FullRpcTransaction(transaction, receipt, block, internalTransactions.map { it.internalTransaction() }.toMutableList())
                    }
                } else {
                    return@flatMap Single.just(FullRpcTransaction(transaction, null, null, mutableListOf()))
                }
            }

        return fullRpcTransactionSingle.flatMap { fullRpcTransaction ->
            rxSingle(rxIoDispatcher) { decorationManager.decorateFullRpcTransaction(fullRpcTransaction) }
        }
    }

    fun getFullTransactionsAfterSingle(fromHash: ByteArray? = null): Single<List<FullTransaction>> =
        rxSingle(rxIoDispatcher) {
            decorationManager.decorateTransactions(storage.getTransactionsAfter(fromHash))
        }

    private suspend fun failPendingTransactions(): List<Transaction> {
        val pendingTransactions = storage.getPendingTransactions()

        if (pendingTransactions.isEmpty()) return listOf()

        val pendingTransactionNonces = pendingTransactions.mapNotNull { it.nonce }.toSet().toList()
        val nonPendingTransactions = storage.getNonPendingTransactionsByNonces(address, pendingTransactionNonces)
        val processedTransactions: MutableList<Transaction> = mutableListOf()

        for (nonPendingTransaction in nonPendingTransactions) {
            // A transaction never replaces itself, even if the pending list went stale before this read.
            val duplicateTransactions = pendingTransactions.filter {
                it.nonce == nonPendingTransaction.nonce && !it.hash.contentEquals(nonPendingTransaction.hash)
            }
            for (transaction in duplicateTransactions) {
                transaction.isFailed = true
                transaction.replacedWith = nonPendingTransaction.hash
                processedTransactions.add(transaction)
            }
        }

        save(processedTransactions)
        return processedTransactions
    }

    data class TransactionWithTags(
        val transaction: FullTransaction,
        val tags: List<String>
    )

    private companion object {
        // Decorators read by hash up to this many transactions and whole tables above it.
        const val REPLACE_BATCH = 100
    }

}
