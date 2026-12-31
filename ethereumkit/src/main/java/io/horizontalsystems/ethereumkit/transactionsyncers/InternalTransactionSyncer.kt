package io.horizontalsystems.ethereumkit.transactionsyncers

import io.horizontalsystems.ethereumkit.core.ITransactionProvider
import io.horizontalsystems.ethereumkit.core.ITransactionStorage
import io.horizontalsystems.ethereumkit.core.ITransactionSyncer
import io.horizontalsystems.ethereumkit.core.rxIoDispatcher
import io.horizontalsystems.ethereumkit.core.toHexString
import io.horizontalsystems.ethereumkit.models.LoadedTransactions
import io.horizontalsystems.ethereumkit.models.ProviderInternalTransaction
import io.reactivex.Single
import kotlinx.coroutines.rx2.rxSingle

class InternalTransactionSyncer(
        private val transactionProvider: ITransactionProvider,
        private val storage: ITransactionStorage
) : ITransactionSyncer {

    // Only the checkpoint block can overlap with storage: the request starts at it (inclusive),
    // so everything above it is new by construction.
    private suspend fun unseen(
        transactions: List<ProviderInternalTransaction>,
        checkpointBlockNumber: Long
    ): List<ProviderInternalTransaction> {
        val checkpointHashes = transactions
            .filter { it.blockNumber == checkpointBlockNumber }
            .map { it.hash }
            .distinctBy { it.toHexString() } // ByteArray equality is by reference

        val stored = storage.getInternalTransactionsByHashes(checkpointHashes)
            .map { it.hashString to it.traceId }
            .toSet()

        return transactions.filterNot { (it.hash.toHexString() to it.traceId) in stored }
    }

    override fun getTransactionsSingle(): Single<LoadedTransactions> =
        rxSingle(rxIoDispatcher) { storage.getLastInternalTransaction()?.blockNumber ?: 0 }
            .flatMap(::syncFrom)

    private fun syncFrom(lastTransactionBlockNumber: Long): Single<LoadedTransactions> {
        val initial = lastTransactionBlockNumber == 0L

        return transactionProvider.getInternalTransactions(lastTransactionBlockNumber)
                .flatMap { providerInternalTransactions ->
                    rxSingle(rxIoDispatcher) { unseen(providerInternalTransactions, lastTransactionBlockNumber) }
                }
                .map { unseenTransactions ->
                    LoadedTransactions(
                        transactions = unseenTransactions.map { it.ethereumTransaction() },
                        initial = initial,
                        internalTransactions = unseenTransactions.map { it.internalTransaction() }
                    )
                }
                .onErrorReturnItem(LoadedTransactions(listOf(), initial))
    }

}
