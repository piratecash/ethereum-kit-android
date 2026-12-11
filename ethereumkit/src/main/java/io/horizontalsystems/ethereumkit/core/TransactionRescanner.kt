package io.horizontalsystems.ethereumkit.core

import io.horizontalsystems.ethereumkit.contracts.ContractEvent
import io.horizontalsystems.ethereumkit.core.storage.TransactionSyncerStateStorage
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.Eip20Event
import io.horizontalsystems.ethereumkit.models.InternalTransaction
import io.horizontalsystems.ethereumkit.models.ProviderInternalTransaction
import io.horizontalsystems.ethereumkit.models.ProviderTokenTransaction
import io.horizontalsystems.ethereumkit.models.ProviderTransaction
import io.horizontalsystems.ethereumkit.models.RescannedTransaction
import io.horizontalsystems.ethereumkit.models.Transaction
import io.horizontalsystems.ethereumkit.models.TransactionLog
import io.horizontalsystems.ethereumkit.models.TransactionReplacement
import io.horizontalsystems.ethereumkit.models.isZero
import io.horizontalsystems.ethereumkit.models.mergedWith
import io.horizontalsystems.ethereumkit.models.transfers
import io.horizontalsystems.ethereumkit.transactionsyncers.EthereumTransactionSyncer
import io.reactivex.schedulers.Schedulers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.rx2.await
import kotlinx.coroutines.withContext
import java.math.BigInteger

/**
 * Re-reads already synced history and replaces what is stored. Stays inside the blocks ordinary sync has passed
 * and never moves its positions forward, so anything newer still arrives the ordinary way.
 */
class TransactionRescanner(
    private val blockchain: IBlockchain,
    private val transactionProvider: ITransactionProvider,
    private val transactionManager: TransactionManager,
    private val storage: ITransactionStorage,
    private val syncerStateStorage: TransactionSyncerStateStorage,
    private val eip20Storage: IEip20Storage
) {
    class IncompleteDataException(message: String) : Exception(message)

    // Conflated: a slow subscriber re-reads once and never holds up the writer.
    private val _rescannedFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val rescannedFlow: Flow<Unit> = _rescannedFlow.asSharedFlow()

    suspend fun rescanHistory() = withContext(rxIoDispatcher) {
        val oldestBlock = storage.getOldestBlockNumber() ?: return@withContext
        val lastTokenBlock = eip20Storage.getLastScannedBlock()
        val lastInternalBlock = lastInternalBlock()
        val lastBlock = syncerStateStorage.get(EthereumTransactionSyncer.SyncerId)?.lastBlockNumber

        store(flow {
            lastTokenBlock?.let { emitAll(transactionProvider.getTokenTransactionPages(oldestBlock, it).map(::tokenReplacements)) }
            lastInternalBlock?.let { emitAll(transactionProvider.getInternalTransactionPages(oldestBlock, it).map(::internalReplacements)) }
            lastBlock?.let { emitAll(transactionProvider.getTransactionPages(oldestBlock, it).map(::transactionReplacements)) }
        })
    }

    suspend fun rescanTransaction(hash: ByteArray): RescannedTransaction? = withContext(rxIoDispatcher) {
        val stored = storage.getTransaction(hash) ?: return@withContext null
        if (stored.blockNumber == null) throw IncompleteDataException("A pending transaction is left to ordinary sync")

        val replacement = fetchReplacement(hash)
        val before = storedData(hash)
        store(flowOf(listOf(replacement)))

        RescannedTransaction(
            transaction = transactionManager.getFullTransactions(listOf(hash)).single(),
            changed = storedData(hash) != before
        )
    }

    private suspend fun store(replacements: Flow<List<TransactionReplacement>>) {
        var written = false
        try {
            replacements.collect { page ->
                if (page.isEmpty()) return@collect
                written = true
                transactionManager.replace(page, eip20Storage)
            }
        } finally {
            if (written) _rescannedFlow.tryEmit(Unit)
        }
    }

    private suspend fun lastInternalBlock(): Long? = storage.getLastInternalTransaction()?.blockNumber

    private fun tokenReplacements(page: List<ProviderTokenTransaction>) =
        page.groupBy { it.hash.toHexString() }.values.map { transfers ->
            TransactionReplacement(transfers.last().ethereumTransaction(), events = transfers.map { it.eip20Event() })
        }

    private fun internalReplacements(page: List<ProviderInternalTransaction>) =
        page.groupBy { it.hash.toHexString() }.values.map { transfers ->
            TransactionReplacement(
                transfers.last().ethereumTransaction(),
                internalTransactions = transfers.map { it.internalTransaction() }
            )
        }

    private fun transactionReplacements(page: List<ProviderTransaction>) =
        page.distinctBy { it.hash.toHexString() }.map {
            val proven = provenAbsence(it.explicitFailed)
            TransactionReplacement(
                it.ethereumTransaction(), it.explicitFailed, inputListed = true, events = proven, internalTransactions = proven
            )
        }

    /** A rejected transaction moved nothing; an empty list for any other one only means the explorer did not say. */
    private fun provenAbsence(explicitFailed: Boolean?): List<Nothing>? =
        if (explicitFailed == true) emptyList() else null

    private suspend fun fetchReplacement(hash: ByteArray): TransactionReplacement {
        val receipt = blockchain.getTransactionReceipt(hash).subscribeOn(Schedulers.io()).await()
        val block = receipt.blockNumber

        val tokenTransfers = transactionProvider.getTokenTransactionPages(block, block, hash).toList().flatten()
            .filter { it.hash.contentEquals(hash) }
        val internalTransfers = transactionProvider.getInternalTransactionPages(block, block, hash).toList().flatten()
            .filter { it.hash.contentEquals(hash) }
        val transaction = transactionProvider.getTransactionPages(block, block, hash).toList().flatten()
            .firstOrNull { it.hash.contentEquals(hash) }

        val listed = listOfNotNull(
            tokenTransfers.lastOrNull()?.ethereumTransaction(),
            internalTransfers.lastOrNull()?.ethereumTransaction(),
            transaction?.ethereumTransaction()
        )
        if (listed.isEmpty()) throw IncompleteDataException("The explorer does not list the transaction")

        val explicitFailed = receipt.status?.let { it == 0L } ?: transaction?.explicitFailed
        val provenAbsence = provenAbsence(explicitFailed)
        val merged = listed.reduce(Transaction::mergedWith)
        return TransactionReplacement(
            // Merging takes an empty input for an unknown one; in the transaction's own row it is a fact.
            transaction = merged.copy(input = transaction?.input ?: merged.input),
            explicitFailed = explicitFailed,
            inputListed = transaction != null,
            events = provenAbsence ?: events(hash, tokenTransfers.map { it.eip20Event() }, receipt.logs),
            internalTransactions = provenAbsence ?: internalTransactions(hash, block, internalTransfers.map { it.internalTransaction() })
        )
    }

    /** Stored events the explorer left out survive only if the receipt proves them; a listed one with the same key wins. */
    private suspend fun events(hash: ByteArray, listed: List<Eip20Event>, logs: List<TransactionLog>): List<Eip20Event> =
        eip20Storage.getEventsByHashes(listOf(hash)).filter { event -> logs.any { it.describes(event) } } + listed

    private suspend fun internalTransactions(hash: ByteArray, block: Long, listed: List<InternalTransaction>): List<InternalTransaction>? {
        val stored = storage.getInternalTransactionsByHashes(listOf(hash)).transfers()
        if (listed.isEmpty()) {
            if (stored.isNotEmpty()) throw IncompleteDataException("The explorer does not list the stored internal transfers")
            return null
        }

        val lastInternalBlock = lastInternalBlock()
        if (lastInternalBlock != null && block <= lastInternalBlock) return listed

        // The highest stored block is where ordinary sync resumes: a row above it would hide the transfers in between.
        if (listed.transfers().any { (transfer, count) -> count > (stored[transfer] ?: 0) }) {
            throw IncompleteDataException("Internal transfers above the synced block are left to ordinary sync")
        }
        return null
    }

    /** Explorers also list deposits and withdrawals of wrapped coins, as transfers from and to the zero address. */
    private fun TransactionLog.describes(event: Eip20Event): Boolean {
        if (address != event.contractAddress) return false

        val words = topics.map { BigInteger(it.stripHexPrefix(), 16) } +
            data.toList().chunked(WORD_SIZE) { BigInteger(1, it.toByteArray()) }
        val from = BigInteger(1, event.from.raw)
        val to = BigInteger(1, event.to.raw)
        // An NFT transfer has the same signature, with the token id as a fourth topic in place of the amount.
        return topics.size < 4 && words == listOf(transfer.word(), from, to, event.value) ||
            event.from.isZero && words == listOf(deposit.word(), to, event.value) ||
            event.to.isZero && words == listOf(withdrawal.word(), from, event.value)
    }

    private fun ContractEvent.word() = BigInteger(1, signature)

    private suspend fun storedData(hash: ByteArray): StoredData {
        val transaction = checkNotNull(storage.getTransaction(hash)) { "Stored transaction disappeared" }

        return StoredData(
            // Arrays compare by reference, so they are compared as hex next to the rest of the row.
            transaction = transaction.copy(hash = hash, input = null, replacedWith = null, authorizationDelegates = null),
            binaryFields = listOf(transaction.input, transaction.replacedWith, transaction.authorizationDelegates).map { it?.toHexString() },
            events = eip20Storage.getEventsByHashes(listOf(hash)).map {
                listOf(it.contractAddress, it.from, it.to, it.value, it.blockNumber, it.tokenName, it.tokenSymbol, it.tokenDecimal)
            }.toSet(),
            internalTransfers = storage.getInternalTransactionsByHashes(listOf(hash)).transfers(),
            tags = storage.getTagNames(hash).toSet()
        )
    }

    private data class StoredData(
        val transaction: Transaction,
        val binaryFields: List<String?>,
        val events: Set<List<Any>>,
        val internalTransfers: Map<Triple<Address, Address, BigInteger>, Int>,
        val tags: Set<String>
    )

    private companion object {
        const val WORD_SIZE = 32

        val transfer = ContractEvent(
            "Transfer", listOf(ContractEvent.Argument.Address, ContractEvent.Argument.Address, ContractEvent.Argument.Uint256)
        )
        val deposit = ContractEvent("Deposit", listOf(ContractEvent.Argument.Address, ContractEvent.Argument.Uint256))
        val withdrawal = ContractEvent("Withdrawal", listOf(ContractEvent.Argument.Address, ContractEvent.Argument.Uint256))
    }
}
