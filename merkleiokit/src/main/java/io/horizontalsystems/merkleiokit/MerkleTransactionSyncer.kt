package io.horizontalsystems.merkleiokit

import io.horizontalsystems.ethereumkit.core.IExtraDecorator
import io.horizontalsystems.ethereumkit.core.ITransactionSyncer
import io.horizontalsystems.ethereumkit.core.TransactionManager
import io.horizontalsystems.ethereumkit.core.storage.TransactionSyncSourceStorage
import io.horizontalsystems.ethereumkit.models.SyncSource
import io.horizontalsystems.ethereumkit.models.LoadedTransactions
import io.horizontalsystems.ethereumkit.models.Transaction
import io.reactivex.Single
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.rx2.rxSingle
import kotlin.jvm.optionals.getOrNull

class MerkleTransactionSyncer(
    private val manager: MerkleTransactionHashManager,
    private val blockchain: MerkleRpcBlockchain,
    private val transactionManager: TransactionManager,
    private val syncSourceStorage: TransactionSyncSourceStorage
) : ITransactionSyncer, IExtraDecorator {

    override val requiresExplorer = false

    override fun getTransactionsSingle(): Single<LoadedTransactions> =
        rxSingle(Dispatchers.IO) { manager.hashes() }
            .flatMap(::sync)

    @OptIn(ExperimentalStdlibApi::class)
    private fun sync(hashes: List<MerkleTransactionHash>): Single<LoadedTransactions> {
        if (hashes.isEmpty()) return Single.just(LoadedTransactions(listOf(), false))

        val singles = hashes.map { tx ->
            blockchain.transaction(tx.hash)
                .map { Pair(tx.hash, it.getOrNull()) }
                .map { Result.success(it) }
                .onErrorReturn { Result.failure(it) }
        }

        val transactionsSingle = Single.merge(singles)
            .filter { it.isSuccess } // Only keep successful ones
            .map { it.getOrThrow() } // Extract the actual value
            .toList()

        return transactionsSingle.flatMap { rpcTransactions ->
            rxSingle(Dispatchers.IO) {
                val completedTxHashes = mutableListOf<ByteArray>()
                val failedTxHashes = mutableListOf<ByteArray>()
                val failedTxs = mutableListOf<Transaction>()

                rpcTransactions.forEach { (hash, rpcTransaction) ->
                    if (rpcTransaction == null) {
                        failedTxHashes.add(hash)

                        transactionManager.getFullTransactions(listOf(hash)).firstOrNull()?.let {
                            failedTxs.add(it.transaction.copy(isFailed = true))
                        }
                    } else if (rpcTransaction.blockNumber != null) {
                        completedTxHashes.add(hash)
                    }
                }

                manager.handle(completedTxHashes + failedTxHashes)
                syncSourceStorage.saveAll(completedTxHashes + failedTxHashes, SyncSource.MERKLE)

                LoadedTransactions(failedTxs, false)
            }
        }
    }

    override suspend fun extra(hash: ByteArray): Map<String, Any> {
        val merkleTransactionHash = manager.hash(hash)

        return if (merkleTransactionHash != null) {
            mapOf(MerkleTransactionAdapter.protectedKey to true)
        } else {
            mapOf()
        }
    }
}
