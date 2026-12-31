package io.horizontalsystems.erc20kit.core

import co.touchlab.kermit.Logger
import io.horizontalsystems.ethereumkit.core.ChainHeadProvider
import io.horizontalsystems.ethereumkit.core.IEip20Storage
import io.horizontalsystems.ethereumkit.core.ITransactionProvider
import io.horizontalsystems.ethereumkit.core.ITransactionSyncer
import io.horizontalsystems.ethereumkit.core.LogScanNotServedException
import io.horizontalsystems.ethereumkit.core.TokenScanListener
import io.horizontalsystems.ethereumkit.core.TokenTransactionProvider
import io.horizontalsystems.ethereumkit.core.TransactionManager
import io.horizontalsystems.ethereumkit.core.storage.TransactionSyncSourceStorage
import io.horizontalsystems.ethereumkit.models.LoadedTransactions
import io.horizontalsystems.ethereumkit.models.ProviderTokenTransaction
import io.horizontalsystems.ethereumkit.models.SyncSource
import io.horizontalsystems.ethereumkit.models.Transaction
import io.reactivex.Single
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.rx2.await
import kotlinx.coroutines.rx2.rxSingle

class Erc20TransactionSyncer(
    private val transactionProvider: ITransactionProvider,
    private val tokenTransactionProvider: TokenTransactionProvider?,
    private val fallbackHistoryBlockWindow: Long,
    private val storage: IEip20Storage,
    private val transactionSaver: TransactionSaver,
    private val syncSourceStorage: TransactionSyncSourceStorage,
    private val chainHeadProvider: ChainHeadProvider,
    private val transactionManager: TransactionManager,
    private val scanListener: TokenScanListener,
    private val log: Logger
) : ITransactionSyncer {

    override fun getTransactionsSingle(): Single<LoadedTransactions> =
        // The heal has to run before this sync reads the cursor, or the run would save a value
        // derived from the foreign one and make it permanent.
        rxSingle(Dispatchers.IO) {
            healForeignCursor()
            storage.getLastScannedBlock() ?: 0L
        }.flatMap(::syncFrom)

    private suspend fun healForeignCursor() {
        val chainHead = chainHeadProvider.liveBlockHeight ?: return
        val cursor = storage.getLastScannedBlock()

        if (storage.clearForeignSyncState(chainHead, CURSOR_SANITY_MARGIN)) {
            log.w { "cleared foreign ERC-20 cursor $cursor, own chain head $chainHead" }
        }
    }

    private fun syncFrom(cursor: Long): Single<LoadedTransactions> {
        val initial = cursor == 0L

        return rxSingle(Dispatchers.IO) { LoadedTransactions(load(cursor), initial) }
            .onErrorReturnItem(LoadedTransactions(listOf(), initial))
    }

    /**
     * Always tries the explorer first (faster, indexed). The node scan stores its rows itself, so none are returned
     * for it.
     */
    private suspend fun load(cursor: Long): List<Transaction> {
        val startBlock = withOverlap(cursor)
        val transfers = try {
            transactionProvider.getTokenTransactions(startBlock).await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            scanNodes(cursor)
            return emptyList()
        }

        saveEvents(transfers)
        // An empty answer has no rows to wait for, but the historical gate has to see that the explorer was reached.
        if (transfers.isEmpty()) finishExplorerSync(startBlock)
        return transfers.map { it.ethereumTransaction() }
    }

    override suspend fun onTransactionsSaved(transactions: List<Transaction>) {
        transactions.mapNotNull { it.blockNumber }.maxOrNull()?.let { finishExplorerSync(it) }
    }

    private suspend fun finishExplorerSync(lastBlock: Long) {
        saveCursor(lastBlock)
        scanListener.onTokenScanClosed()
    }

    private suspend fun scanNodes(cursor: Long) {
        val provider = tokenTransactionProvider ?: return scanListener.onTokenScanClosed()

        try {
            val head = provider.fetchBlockNumber()
            val startBlock = scanStart(cursor, head)
            log.w { "explorer failed, using own-chain RPC logs fallback from block $startBlock" }
            scanListener.onTokenBlocksScanned(startBlock)
            provider.scanTokenTransactions(startBlock, head).collect { savePortion(it, cursor) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: LogScanNotServedException) {
            log.w { "no node is able to scan RPC logs" }
            scanListener.onTokenScanClosed()
        } catch (e: Throwable) {
            // Without the exception itself: its text may contain the node's address with a key.
            log.w { "RPC logs scan interrupted (${e.javaClass.simpleName})" }
        }
    }

    private suspend fun scanStart(cursor: Long, head: Long): Long {
        if (cursor > 0) return withOverlap(cursor)

        val recentStart = maxOf(head - fallbackHistoryBlockWindow, 0L)
        val saved = storage.getNodeScannedBlock()
        // The nodes may no longer keep much older blocks; the explorer still reads them once it answers.
        if (saved != null && saved >= recentStart - fallbackHistoryBlockWindow) return withOverlap(saved)

        // Stored before the first request, or a retry would start from a newer head and leave a gap.
        return recentStart.also { storage.saveNodeScannedBlock(it) }
    }

    private suspend fun savePortion(portion: TokenTransactionProvider.TokenTransactionsResult, cursor: Long) {
        saveEvents(portion.transactions)
        transactionManager.handle(portion.transactions.map { it.ethereumTransaction() }, initial = cursor == 0L)
        if (cursor == 0L) {
            storage.saveNodeScannedBlock(portion.lastScannedBlock)
        } else {
            saveCursor(portion.lastScannedBlock)
        }
        scanListener.onTokenBlocksScanned(portion.lastScannedBlock)
    }

    private suspend fun saveEvents(transfers: List<ProviderTokenTransaction>) {
        transactionSaver.handle(transfers)
        syncSourceStorage.saveAll(transfers.map { it.hash }, SyncSource.ERC20_SYNCER)
    }

    private suspend fun saveCursor(blockNumber: Long) {
        storage.saveSyncBlockInfo(lastScannedBlock = blockNumber, historicalMinScannedBlock = null)
    }

    /** Overlap to survive small reorgs/late indexing. */
    private fun withOverlap(blockNumber: Long) = maxOf(blockNumber - SAFETY_OVERLAP, 0L)

    companion object {
        private const val SAFETY_OVERLAP = 6L

        // A live RPC never lags this far behind its own chain, so a cursor above the head by this
        // much (~11 days of blocks on a 1 s chain) can only have come from a foreign chain.
        private const val CURSOR_SANITY_MARGIN = 1_000_000L
    }
}
