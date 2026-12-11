package io.horizontalsystems.ethereumkit.transactionsyncers

import io.horizontalsystems.ethereumkit.core.ITransactionProvider
import io.horizontalsystems.ethereumkit.core.ITransactionSyncer
import io.horizontalsystems.ethereumkit.core.rxIoDispatcher
import io.horizontalsystems.ethereumkit.core.storage.TransactionSyncSourceStorage
import io.horizontalsystems.ethereumkit.core.storage.TransactionSyncerStateStorage
import io.horizontalsystems.ethereumkit.models.ProviderTransaction
import io.horizontalsystems.ethereumkit.models.SyncSource
import io.horizontalsystems.ethereumkit.models.Transaction
import io.horizontalsystems.ethereumkit.models.TransactionSyncerState
import io.reactivex.Single
import kotlinx.coroutines.rx2.rxSingle

class EthereumTransactionSyncer(
        private val transactionProvider: ITransactionProvider,
        private val storage: TransactionSyncerStateStorage,
        private val syncSourceStorage: TransactionSyncSourceStorage
) : ITransactionSyncer {

    companion object {
        const val SyncerId = "ethereum-transaction-syncer"
    }

    override fun getTransactionsSingle(): Single<Pair<List<Transaction>, Boolean>> =
        rxSingle(rxIoDispatcher) { storage.get(SyncerId)?.lastBlockNumber ?: 0 }
            .flatMap(::syncFrom)

    private fun syncFrom(lastTransactionBlockNumber: Long): Single<Pair<List<Transaction>, Boolean>> {
        val initial = lastTransactionBlockNumber == 0L

        return transactionProvider.getTransactions(lastTransactionBlockNumber + 1)
                .flatMap { providerTransactions ->
                    rxSingle(rxIoDispatcher) {
                        handle(providerTransactions)
                        syncSourceStorage.saveAll(
                            providerTransactions.map { it.hash },
                            SyncSource.ETHERSCAN
                        )
                        providerTransactions
                    }
                }
                .map { providerTransactions ->
                    Pair(providerTransactions.map { it.ethereumTransaction() }, initial)
                }
                .onErrorReturnItem(Pair(listOf(), initial))
    }

    private suspend fun handle(transactions: List<ProviderTransaction>) {
        val maxBlockNumber = transactions.maxOfOrNull { it.blockNumber } ?: return
        val syncerState = TransactionSyncerState(SyncerId, maxBlockNumber)

        storage.save(syncerState)
    }

}
