package io.horizontalsystems.ethereumkit.transactionsyncers

import co.touchlab.kermit.Logger
import io.horizontalsystems.ethereumkit.api.jsonrpc.models.RpcTransactionReceipt
import io.horizontalsystems.ethereumkit.core.IBlockchain
import io.horizontalsystems.ethereumkit.core.ITransactionStorage
import io.horizontalsystems.ethereumkit.core.ITransactionSyncer
import io.horizontalsystems.ethereumkit.core.TransactionManager
import io.horizontalsystems.ethereumkit.core.rxIoDispatcher
import io.horizontalsystems.ethereumkit.models.LoadedTransactions
import io.horizontalsystems.ethereumkit.models.Transaction
import io.reactivex.Single
import kotlinx.coroutines.rx2.rxSingle

/**
 * Syncer that checks pending transactions (blockNumber = null) for confirmation status.
 *
 * When a transaction is sent from the wallet, it's stored with blockNumber = null.
 * This syncer queries the blockchain via RPC to check if pending transactions
 * have been confirmed (included in a block), and updates their blockNumber accordingly.
 */
class PendingTransactionSyncer(
    private val storage: ITransactionStorage,
    private val blockchain: IBlockchain,
    private val transactionManager: TransactionManager,
    private val logger: Logger
) : ITransactionSyncer {

    override val requiresExplorer = false

    override fun getTransactionsSingle(): Single<LoadedTransactions> =
        rxSingle(rxIoDispatcher) { storage.getPendingTransactions() }
            .flatMap(::confirm)

    private fun confirm(pendingTransactions: List<Transaction>): Single<LoadedTransactions> {
        if (pendingTransactions.isEmpty()) {
            return Single.just(LoadedTransactions(listOf(), false))
        }

        logger.d { "Checking ${pendingTransactions.size} pending transaction(s) for confirmation" }

        val singles = pendingTransactions.map { pendingTx ->
            blockchain.getTransactionReceipt(pendingTx.hash)
                .map<Transaction?> { receipt ->
                    // Build confirmed transaction from receipt
                    Transaction(
                        hash = pendingTx.hash,
                        timestamp = pendingTx.timestamp,
                        isFailed = determineFailedStatus(receipt, pendingTx.gasLimit),
                        blockNumber = receipt.blockNumber,
                        transactionIndex = receipt.transactionIndex.toInt(),
                        from = receipt.from,
                        to = receipt.to ?: pendingTx.to,
                        value = pendingTx.value,
                        input = pendingTx.input,
                        nonce = pendingTx.nonce,
                        gasPrice = receipt.effectiveGasPrice,
                        maxFeePerGas = pendingTx.maxFeePerGas,
                        maxPriorityFeePerGas = pendingTx.maxPriorityFeePerGas,
                        gasLimit = pendingTx.gasLimit,
                        gasUsed = receipt.gasUsed
                    )
                }
                .onErrorResumeNext { error ->
                    logger.e(error) { "Error checking ${pendingTx.hashString}" }
                    Single.just(null)
                }
        }

        return Single.zip(singles) { results ->
            @Suppress("UNCHECKED_CAST")
            results
                .mapNotNull { it as? Transaction }
                .filter { it.blockNumber != null }
        }.flatMap { confirmedTransactions ->
            rxSingle(rxIoDispatcher) {
                if (confirmedTransactions.isNotEmpty()) {
                    // Single call to handle() with all confirmed transactions - avoids race condition
                    transactionManager.handle(confirmedTransactions)
                    logger.d { "Persisted ${confirmedTransactions.size} confirmed transaction(s)" }
                }

                // Return empty list since we've already handled via transactionManager
                LoadedTransactions(listOf(), false)
            }
        }
    }

    /**
     * Determines if a transaction failed based on the receipt status.
     *
     * Post-Byzantium (EIP-658): status field is present
     *   - status == 0: transaction failed (reverted)
     *   - status == 1: transaction succeeded
     *
     * Pre-Byzantium: status field is null
     *   - Fallback heuristic: if all gas was consumed, transaction likely failed
     *   - This is not 100% reliable but is the best available indicator
     *
     * @param receipt The transaction receipt from the blockchain
     * @param gasLimit The gas limit from the original transaction (for fallback heuristic)
     * @return true if the transaction failed, false otherwise
     */
    private fun determineFailedStatus(receipt: RpcTransactionReceipt, gasLimit: Long?): Boolean {
        return when (receipt.status) {
            0L -> true   // Explicitly failed (post-Byzantium)
            1L -> false  // Explicitly succeeded (post-Byzantium)
            null -> {
                // Pre-Byzantium fallback: if all gas was consumed, likely failed
                // Note: This heuristic can have false positives for gas-intensive operations
                gasLimit?.let { limit -> receipt.gasUsed >= limit } ?: false
            }
            else -> false  // Unknown status value, assume success
        }
    }
}
