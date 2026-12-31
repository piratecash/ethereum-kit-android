package io.horizontalsystems.erc20kit.core

import co.touchlab.kermit.Logger
import io.horizontalsystems.ethereumkit.core.ChainHeadProvider
import io.horizontalsystems.ethereumkit.core.IEip20Storage
import io.horizontalsystems.ethereumkit.core.ITransactionProvider
import io.horizontalsystems.ethereumkit.core.LogScanNotServedException
import io.horizontalsystems.ethereumkit.core.TokenScanListener
import io.horizontalsystems.ethereumkit.core.TokenTransactionProvider
import io.horizontalsystems.ethereumkit.core.TransactionManager
import io.horizontalsystems.ethereumkit.core.storage.TransactionSyncSourceStorage
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.Eip20Event
import io.horizontalsystems.ethereumkit.models.ProviderEip1155Transaction
import io.horizontalsystems.ethereumkit.models.ProviderEip721Transaction
import io.horizontalsystems.ethereumkit.models.ProviderInternalTransaction
import io.horizontalsystems.ethereumkit.models.ProviderTokenTransaction
import io.horizontalsystems.ethereumkit.models.ProviderTransaction
import io.horizontalsystems.ethereumkit.models.Transaction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.reactivex.Single
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.math.BigInteger

// Four distinct addresses: reusing one would hide any mix-up between these roles.
internal val transferSenderAddress = Address("0x0000000000000000000000000000000000000001")
internal val transferRecipientAddress = Address("0x0000000000000000000000000000000000000002")
internal val tokenContractAddress = Address("0x0000000000000000000000000000000000000003")
internal val transactionSenderAddress = Address("0x0000000000000000000000000000000000000004")
internal val testHash = ByteArray(32) { it.toByte() }

internal fun createTokenTransaction(
    blockNumber: Long,
    transactionSender: Address? = null
) = ProviderTokenTransaction(
    blockNumber = blockNumber,
    timestamp = 1000L,
    hash = testHash,
    nonce = 1L,
    blockHash = ByteArray(32),
    from = transferSenderAddress,
    contractAddress = tokenContractAddress,
    to = transferRecipientAddress,
    value = BigInteger.ONE,
    tokenName = "Test",
    tokenSymbol = "TST",
    tokenDecimal = 18,
    transactionIndex = 0,
    gasLimit = 21000L,
    gasPrice = 1000L,
    gasUsed = 21000L,
    cumulativeGasUsed = 21000L,
    input = null,
    transactionSender = transactionSender
)

class Erc20TransactionSyncerTest {

    private val transactionProvider = FakeTransactionProvider()
    private val transactionManager = mockk<TransactionManager>(relaxed = true)
    private val scanListener = RecordingScanListener()
    private val explorerDown = Single.error<List<ProviderTokenTransaction>>(RuntimeException("Etherscan unavailable"))

    @Before
    fun setUp() {
        // The module's unit tests have no Android stubs, so a real log writer would hit android.util.Log.
        Logger.setLogWriters(emptyList())
    }

    private fun createSyncer(
        storage: IEip20Storage,
        etherscanResult: Single<List<ProviderTokenTransaction>> =
            Single.just(listOf(createTokenTransaction(2000L))),
        tokenTransactionProvider: TokenTransactionProvider? = FakeTokenTransactionProvider(),
        liveBlockHeight: Long? = null
    ): Erc20TransactionSyncer {
        transactionProvider.tokenTransactions = etherscanResult

        val transactionSaver = TransactionSaver(storage)
        val syncSourceStorage = mockk<TransactionSyncSourceStorage>(relaxed = true)

        return Erc20TransactionSyncer(
            transactionProvider = transactionProvider,
            tokenTransactionProvider = tokenTransactionProvider,
            fallbackHistoryBlockWindow = 1000L,
            storage = storage,
            transactionSaver = transactionSaver,
            syncSourceStorage = syncSourceStorage,
            chainHeadProvider = FakeChainHeadProvider(liveBlockHeight),
            transactionManager = transactionManager,
            scanListener = scanListener,
            log = Logger
        )
    }

    @Test
    fun getTransactionsSingle_successfulSync_savesSyncBlockInfo() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = 1000L)
        val syncer = createSyncer(storage)

        val loaded = syncer.getTransactionsSingle().blockingGet()
        assertNull("The rows are not stored yet", storage.savedLastScannedBlock)
        syncer.onTransactionsSaved(loaded.transactions)

        assertEquals(
            "saveSyncBlockInfo must be called with the max block from synced transactions",
            2000L,
            storage.savedLastScannedBlock
        )
    }

    @Test
    fun getTransactionsSingle_subsequentSync_usesUpdatedLastScannedBlock() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = 1000L)
        val syncer = createSyncer(storage)

        syncer.onTransactionsSaved(syncer.getTransactionsSingle().blockingGet().transactions)

        assertEquals(
            "After sync, getLastScannedBlock should return the updated value",
            2000L,
            storage.getLastScannedBlock()
        )
    }

    @Test
    fun getTransactionsSingle_tokenTransaction_omitsTokenFieldsFromNativeTransaction() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = 1000L)
        val syncer = createSyncer(storage)

        val transaction = syncer.getTransactionsSingle().blockingGet().transactions.single()

        assertNull(transaction.to)
        assertNull(transaction.value)
        assertEquals(BigInteger.ONE, storage.savedEvents.single().value)
    }

    @Test
    fun getTransactionsSingle_noTransactionSender_claimsNoSender() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = 1000L)
        val syncer = createSyncer(storage)

        val transaction = syncer.getTransactionsSingle().blockingGet().transactions.single()

        assertNull("Transfer sender must never be passed off as the transaction sender", transaction.from)
        assertEquals(transferSenderAddress, storage.savedEvents.single().from)
    }

    @Test
    fun getTransactionsSingle_withTransactionSender_usesItInsteadOfTransferSender() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = 1000L)
        val syncer = createSyncer(
            storage = storage,
            etherscanResult = Single.just(
                listOf(createTokenTransaction(2000L, transactionSender = transactionSenderAddress))
            )
        )

        val transaction = syncer.getTransactionsSingle().blockingGet().transactions.single()

        assertEquals(transactionSenderAddress, transaction.from)
        assertEquals(transferSenderAddress, storage.savedEvents.single().from)
    }

    @Test
    fun getTransactionsSingle_explorerFails_storesEachPortionBeforeMovingCursor() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = 1000L)
        val cursorsWhenRowsStored = mutableListOf<Long?>()
        coEvery { transactionManager.handle(any(), any()) } coAnswers {
            assertEquals("Events come first", firstArg<List<Transaction>>().single().blockNumber, storage.savedEvents.single().blockNumber)
            cursorsWhenRowsStored += storage.getLastScannedBlock()
            emptyList()
        }
        val syncer = createSyncer(storage, explorerDown, FakeTokenTransactionProvider(portion(2000L), portion(3000L)))

        val result = syncer.getTransactionsSingle().blockingGet()

        assertEquals("Already stored, so the manager must not publish them again", emptyList<Any>(), result.transactions)
        assertEquals(listOf<Long?>(1000L, 2000L), cursorsWhenRowsStored)
        assertEquals(3000L, storage.getLastScannedBlock())
        assertEquals(listOf(994L, 2000L, 3000L), scanListener.scanned)
        assertFalse(scanListener.closed)
    }

    @Test
    fun getTransactionsSingle_scanBreaksAfterFirstPortion_keepsItsPosition() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = 1000L)
        val syncer = createSyncer(storage, explorerDown, FakeTokenTransactionProvider(portion(2000L), error = IOException("node down")))

        syncer.getTransactionsSingle().blockingGet()

        assertEquals(2000L, storage.getLastScannedBlock())
        assertEquals(listOf(994L, 2000L), scanListener.scanned)
        assertFalse("The rest is unfinished, so the counter stays", scanListener.closed)
    }

    @Test
    fun getTransactionsSingle_storingRowsOfPortionFails_keepsCursor() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = 1000L)
        coEvery { transactionManager.handle(any(), any()) } throws IllegalStateException("disk full")
        val syncer = createSyncer(storage, explorerDown, FakeTokenTransactionProvider(portion(2000L)))

        syncer.getTransactionsSingle().blockingGet()

        assertEquals(1000L, storage.getLastScannedBlock())
        assertEquals(listOf(994L), scanListener.scanned)
    }

    @Test
    fun getTransactionsSingle_explorerFails_initialFallback_doesNotPersistCursor() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = null)
        val syncer = createSyncer(storage, explorerDown, FakeTokenTransactionProvider(portion(3000L)))

        syncer.getTransactionsSingle().blockingGet()

        coVerify(exactly = 1) { transactionManager.handle(match { it.size == 1 }, true) }
        assertEquals("Transfers the window scan found are still saved", 1, storage.savedEvents.size)
        assertEquals(
            "A window scan says nothing about older history, so the explorer must still fetch it",
            0,
            storage.saveSyncBlockInfoCallCount
        )
        assertNull(storage.getLastScannedBlock())
    }

    @Test
    fun getTransactionsSingle_initialScanInterrupted_restartContinuesFromLastPortion() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = null)
        createSyncer(storage, explorerDown, FakeTokenTransactionProvider(portion(4500L), error = IOException("node down")))
            .getTransactionsSingle().blockingGet()
        val restarted = FakeTokenTransactionProvider(head = 6000L)

        createSyncer(storage, explorerDown, restarted).getTransactionsSingle().blockingGet()

        assertEquals(4494L..6000L, restarted.scannedRange)
    }

    @Test
    fun getTransactionsSingle_firstInitialPortionFails_nextScanDoesNotStartHigher() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = null)
        createSyncer(storage, explorerDown, FakeTokenTransactionProvider(head = 5000L, error = IOException("node down")))
            .getTransactionsSingle().blockingGet()
        val retried = FakeTokenTransactionProvider(head = 6000L)

        createSyncer(storage, explorerDown, retried).getTransactionsSingle().blockingGet()

        assertEquals(3994L..6000L, retried.scannedRange)
    }

    // An empty answer may only mean that the explorer has not indexed a transfer yet.
    @Test
    fun getTransactionsSingle_explorerAnswersEmpty_savesCursorAndKeepsNodePosition() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = null)
        storage.saveNodeScannedBlock(4500L)

        createSyncer(storage, Single.just(emptyList())).getTransactionsSingle().blockingGet()

        assertEquals("The historical gate has to see that the explorer was reached", 0L, storage.getLastScannedBlock())
        assertEquals(4500L, storage.getNodeScannedBlock())
        assertTrue(scanListener.closed)
    }

    @Test
    fun getTransactionsSingle_noNodeCanScan_closesScan() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = 1000L)
        val provider = FakeTokenTransactionProvider(error = LogScanNotServedException(IOException("range")))

        createSyncer(storage, explorerDown, provider).getTransactionsSingle().blockingGet()

        assertTrue(scanListener.closed)
        assertEquals(1000L, storage.getLastScannedBlock())
    }

    @Test
    fun getTransactionsSingle_explorerAnswers_closesScanOnlyAfterRowsAreStored() = runTest {
        val provider = FakeTokenTransactionProvider(portion(3000L))
        val syncer = createSyncer(
            FakeEip20Storage(lastScannedBlock = 1000L),
            Single.just(listOf(createTokenTransaction(2000L))),
            provider
        )

        val loaded = syncer.getTransactionsSingle().blockingGet()
        assertFalse(scanListener.closed)
        syncer.onTransactionsSaved(loaded.transactions)

        assertTrue(scanListener.closed)
        assertNull(provider.scannedRange)
    }

    // Otherwise a wallet reopened after a long time would ask for blocks no node keeps any more, forever.
    @Test
    fun getTransactionsSingle_savedNodePositionTooOld_startsFromRecentBlocks() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = null)
        storage.saveNodeScannedBlock(2_999L)
        val provider = FakeTokenTransactionProvider(head = 5_000L)

        createSyncer(storage, explorerDown, provider).getTransactionsSingle().blockingGet()

        assertEquals(4_000L..5_000L, provider.scannedRange)
    }

    @Test
    fun getTransactionsSingle_savedNodePositionOlderThanWindow_leavesNoGap() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = null)
        storage.saveNodeScannedBlock(3_000L)
        val provider = FakeTokenTransactionProvider(head = 5_000L)

        createSyncer(storage, explorerDown, provider).getTransactionsSingle().blockingGet()

        assertEquals(2_994L..5_000L, provider.scannedRange)
    }

    @Test
    fun getTransactionsSingle_explorerFails_noFallbackProvider_returnsEmptyAndPersistsNothing() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = 1000L)
        val syncer = createSyncer(
            storage = storage,
            etherscanResult = explorerDown,
            tokenTransactionProvider = null
        )

        val result = syncer.getTransactionsSingle().blockingGet()

        assertEquals(emptyList<Any>(), result.transactions)
        assertEquals(0, storage.saveSyncBlockInfoCallCount)
        assertEquals(1000L, storage.getLastScannedBlock())
        assertTrue("Nothing can count the blocks down", scanListener.closed)
    }

    @Test
    fun getTransactionsSingle_bothFail_doesNotSaveSyncBlockInfo() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = 1000L)
        val syncer = createSyncer(
            storage = storage,
            etherscanResult = explorerDown,
            tokenTransactionProvider = FakeTokenTransactionProvider(error = IOException("node down"))
        )

        val result = syncer.getTransactionsSingle().blockingGet()

        assertEquals(emptyList<Any>(), result.transactions)
        assertNull(
            "saveSyncBlockInfo must NOT be called when both providers fail",
            storage.savedLastScannedBlock
        )
    }

    @Test
    fun getTransactionsSingle_cursorAboveChainHead_clearsStateBeforeReading_andSyncsAsInitial() = runTest {
        val storage = FakeEip20Storage(
            lastScannedBlock = FOREIGN_CURSOR,
            historicalMinScannedBlock = FOREIGN_CURSOR
        )
        val syncer = createSyncer(storage = storage, liveBlockHeight = CHAIN_HEAD)

        val result = syncer.getTransactionsSingle().blockingGet()

        assertEquals(
            "The foreign cursor must be gone before this sync reads it",
            0L,
            transactionProvider.tokenTransactionsStartBlock
        )
        syncer.onTransactionsSaved(result.transactions)
        assertTrue("A healed sync is the wallet's first real token sync", result.initial)
        assertNull(storage.getHistoricalMinScannedBlock())
        assertEquals(2000L, storage.savedLastScannedBlock)
    }

    @Test
    fun getTransactionsSingle_cursorBelowChainHead_keepsCursor() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = 1000L)
        val syncer = createSyncer(storage = storage, liveBlockHeight = CHAIN_HEAD)

        syncer.getTransactionsSingle().blockingGet()

        assertEquals(994L, transactionProvider.tokenTransactionsStartBlock)
    }

    @Test
    fun getTransactionsSingle_cursorWithinMargin_keepsCursor() = runTest {
        val cursor = CHAIN_HEAD + 999_000L
        val storage = FakeEip20Storage(lastScannedBlock = cursor)
        val syncer = createSyncer(storage = storage, liveBlockHeight = CHAIN_HEAD)

        syncer.getTransactionsSingle().blockingGet()

        assertEquals(cursor - 6L, transactionProvider.tokenTransactionsStartBlock)
    }

    @Test
    fun getTransactionsSingle_noLiveHeadYet_skipsHeal() = runTest {
        val storage = FakeEip20Storage(lastScannedBlock = FOREIGN_CURSOR)
        val syncer = createSyncer(storage = storage, liveBlockHeight = null)

        syncer.getTransactionsSingle().blockingGet()

        assertEquals(
            "Without a head from the RPC there is nothing to compare the cursor against",
            FOREIGN_CURSOR - 6L,
            transactionProvider.tokenTransactionsStartBlock
        )
    }

    companion object {
        private const val CHAIN_HEAD = 60_000_000L
        private const val FOREIGN_CURSOR = 121_100_220L
    }
}

private fun portion(lastBlock: Long) =
    TokenTransactionProvider.TokenTransactionsResult(listOf(createTokenTransaction(lastBlock)), lastBlock)

private class RecordingScanListener : TokenScanListener {
    val scanned = mutableListOf<Long>()
    var closed = false
        private set

    override fun onTokenBlocksScanned(blockNumber: Long) {
        scanned += blockNumber
    }

    override fun onTokenScanClosed() {
        closed = true
    }
}

/** Delivers [portions], then fails with [error] if there is one. */
private class FakeTokenTransactionProvider(
    private vararg val portions: TokenTransactionProvider.TokenTransactionsResult,
    private val head: Long = 5000L,
    private val error: Throwable? = null
) : TokenTransactionProvider {
    var scannedRange: LongRange? = null
        private set

    override fun scanTokenTransactions(fromBlock: Long, toBlock: Long) = flow {
        scannedRange = fromBlock..toBlock
        portions.forEach { emit(it) }
        error?.let { throw it }
    }

    override suspend fun fetchBlockNumber() = head
    override suspend fun getTokenTransactions(startBlock: Long) = error("unused")
    override suspend fun getTokenTransactions(fromBlock: Long, toBlock: Long) = error("unused")
}

private class FakeChainHeadProvider(override val liveBlockHeight: Long?) : ChainHeadProvider

private class FakeTransactionProvider : ITransactionProvider {
    var tokenTransactions: Single<List<ProviderTokenTransaction>> = Single.just(emptyList())
    var tokenTransactionsStartBlock: Long? = null
        private set

    override fun getTransactions(startBlock: Long) = Single.just(emptyList<ProviderTransaction>())

    override fun getInternalTransactions(startBlock: Long) =
        Single.just(emptyList<ProviderInternalTransaction>())

    override fun getInternalTransactionsAsync(hash: ByteArray) =
        Single.just(emptyList<ProviderInternalTransaction>())

    override fun getTokenTransactions(startBlock: Long): Single<List<ProviderTokenTransaction>> {
        tokenTransactionsStartBlock = startBlock
        return tokenTransactions
    }

    override fun getEip721Transactions(startBlock: Long) =
        Single.just(emptyList<ProviderEip721Transaction>())

    override fun getEip1155Transactions(startBlock: Long) =
        Single.just(emptyList<ProviderEip1155Transaction>())

    override fun getTransactionPages(startBlock: Long, endBlock: Long, requiredHash: ByteArray?) =
        emptyFlow<List<ProviderTransaction>>()

    override fun getInternalTransactionPages(startBlock: Long, endBlock: Long, requiredHash: ByteArray?) =
        emptyFlow<List<ProviderInternalTransaction>>()

    override fun getTokenTransactionPages(startBlock: Long, endBlock: Long, requiredHash: ByteArray?) =
        emptyFlow<List<ProviderTokenTransaction>>()
}

internal class FakeEip20Storage(
    private var lastScannedBlock: Long? = null,
    private var historicalMinScannedBlock: Long? = null
) : IEip20Storage {
    var savedEvents: List<Eip20Event> = emptyList()
        private set
    var savedIfAbsentEvents: List<Eip20Event> = emptyList()
        private set
    var savedLastScannedBlock: Long? = null
        private set
    var saveSyncBlockInfoCallCount = 0
        private set

    override suspend fun getLastEvent(): Eip20Event? = null
    override suspend fun getEarliestEip20Event(): Eip20Event? = null
    override suspend fun save(events: List<Eip20Event>) {
        savedEvents = events
    }
    override suspend fun saveIfAbsent(events: List<Eip20Event>) {
        savedIfAbsentEvents = events
    }
    override suspend fun getEvents(): List<Eip20Event> = savedEvents
    override suspend fun getEventsByHashes(hashes: List<ByteArray>): List<Eip20Event> = emptyList()
    override suspend fun replaceEventsByHashes(hashes: List<ByteArray>, events: List<Eip20Event>) = error("unused")
    override suspend fun deleteZeroValueDuplicate(
        hash: ByteArray, contractAddress: Address, from: Address, to: Address
    ) {}

    override suspend fun getLastScannedBlock(): Long? = lastScannedBlock
    override suspend fun getHistoricalMinScannedBlock(): Long? = historicalMinScannedBlock

    override suspend fun saveSyncBlockInfo(
        lastScannedBlock: Long?,
        historicalMinScannedBlock: Long?
    ) {
        saveSyncBlockInfoCallCount++
        savedLastScannedBlock = lastScannedBlock
        lastScannedBlock?.let {
            this.lastScannedBlock = it
        }
        historicalMinScannedBlock?.let {
            this.historicalMinScannedBlock = it
        }
    }

    private var nodeScannedBlock: Long? = null

    override suspend fun getNodeScannedBlock(): Long? = nodeScannedBlock

    override suspend fun saveNodeScannedBlock(blockNumber: Long) {
        nodeScannedBlock = blockNumber
    }

    override suspend fun clearForeignSyncState(chainHead: Long, margin: Long): Boolean {
        val limit = chainHead + margin
        val foreign = (lastScannedBlock ?: 0L) > limit || (historicalMinScannedBlock ?: 0L) > limit

        if (foreign) {
            lastScannedBlock = null
            historicalMinScannedBlock = null
        }
        return foreign
    }
}
