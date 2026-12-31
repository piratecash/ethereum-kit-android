package io.horizontalsystems.ethereumkit.core

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import co.touchlab.kermit.Logger
import io.horizontalsystems.ethereumkit.api.jsonrpc.models.RpcTransactionReceipt
import io.horizontalsystems.ethereumkit.core.storage.Eip20Database
import io.horizontalsystems.ethereumkit.core.storage.Eip20Storage
import io.horizontalsystems.ethereumkit.core.storage.TransactionDatabase
import io.horizontalsystems.ethereumkit.core.storage.TransactionStorage
import io.horizontalsystems.ethereumkit.core.storage.TransactionSyncSourceStorage
import io.horizontalsystems.ethereumkit.core.storage.TransactionSyncerStateStorage
import io.horizontalsystems.ethereumkit.decorations.DecorationManager
import io.horizontalsystems.ethereumkit.decorations.EthereumDecorator
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.Eip20Event
import io.horizontalsystems.ethereumkit.models.InternalTransaction
import io.horizontalsystems.ethereumkit.models.Transaction
import io.horizontalsystems.ethereumkit.models.TransactionLog
import io.horizontalsystems.ethereumkit.models.TransactionSyncerState
import io.horizontalsystems.ethereumkit.models.TransactionTag
import io.horizontalsystems.ethereumkit.transactionsyncers.EthereumTransactionSyncer
import io.horizontalsystems.ethereumkit.transactionsyncers.InternalTransactionSyncer
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.reactivex.Single
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.math.BigInteger

/** Real Room databases and the real provider over HTTP; only the RPC node is a mock. */
@RunWith(RobolectricTestRunner::class)
class TransactionRescannerTest {

    private val user = Address("0x1111111111111111111111111111111111111111")
    private val other = Address("0x2222222222222222222222222222222222222222")
    private val token = Address("0xdac17f958d2ee523a2206206994597c13d831ec7")
    private val zero = Address("0x0000000000000000000000000000000000000000")

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val transactionDatabase = Room.inMemoryDatabaseBuilder(context, TransactionDatabase::class.java).build()
    private val eip20Database = Room.inMemoryDatabaseBuilder(context, Eip20Database::class.java).build()
    private val storage = TransactionStorage(transactionDatabase)
    private val eip20Storage = Eip20Storage(eip20Database)
    private val syncerStateStorage = TransactionSyncerStateStorage(transactionDatabase)
    private val syncSourceStorage = TransactionSyncSourceStorage(transactionDatabase.transactionSyncSourceDao())
    private val blockchain = mockk<IBlockchain>()
    private val explorer = FakeExplorer(user, PAGE_SIZE)
    private val fallbackExplorer = FakeExplorer(user, PAGE_SIZE)

    private var decorationFails = false
    private val decorationManager = DecorationManager(user, storage, AccountDelegationState()).apply {
        addTransactionDecorator(EthereumDecorator(user))
        addExtraDecorator(object : IExtraDecorator {
            override suspend fun extra(hash: ByteArray): Map<String, Any> =
                if (decorationFails) error("decoration failed") else emptyMap()
        })
    }
    private val manager = TransactionManager(user, storage, decorationManager, blockchain, mockk())

    @Before
    fun setUp() {
        Logger.setLogWriters(emptyList())
        // Registers the Keccak digest, as the app does. Robolectric on Linux resets the providers before every test.
        EthereumKit.init()
    }

    @After
    fun tearDown() {
        explorer.shutdown()
        fallbackExplorer.shutdown()
        transactionDatabase.close()
        eip20Database.close()
    }

    // region history: replacement rules

    @Test
    fun rescanHistory_explicitSuccess_clearsStuckFailure() = runTest {
        givenSyncedHistory(transaction(1, 10).copy(isFailed = true, replacedWith = hash(9)))
        explorer.transactions += transactionRow(1, 10)

        rescanner().rescanHistory()

        val stored = stored(1)
        assertFalse(stored.isFailed)
        assertNull(stored.replacedWith)
    }

    @Test
    fun rescanHistory_guessedStatus_keepsStoredOne() = runTest {
        givenSyncedHistory(transaction(1, 10), transaction(2, 11).copy(isFailed = true))
        // Gas fully used looks like a failure, unused gas like a success; neither row states the status.
        explorer.transactions += transactionRow(1, 10, gasUsed = GAS_LIMIT, status = null, isError = null)
        explorer.transactions += transactionRow(2, 11, status = null, isError = null)
        eip20Storage.save(listOf(event(1, 10)))

        rescanner().rescanHistory()

        assertFalse(stored(1).isFailed)
        assertTrue(stored(2).isFailed)
        assertEquals(1, eip20Storage.getEvents().size)
    }

    @Test
    fun rescanHistory_rejectedTransaction_losesEventsAndInternalTransactions() = runTest {
        givenSyncedHistory(transaction(1, 10), transaction(2, 11), transaction(3, 12))
        eip20Storage.save(listOf(event(1, 10), event(2, 11), event(3, 12)))
        storage.saveInternalTransactions(listOf(internal(1, 10, "0"), internal(2, 11, "0"), internal(3, 12, "0")))
        explorer.transactions += transactionRow(1, 10, status = "0")
        explorer.transactions += transactionRow(2, 11, status = null, isError = "1")
        explorer.transactions += transactionRow(3, 12)

        rescanner().rescanHistory()

        assertTrue(stored(1).isFailed)
        assertTrue(stored(2).isFailed)
        assertEquals(listOf(hexOf(3)), eip20Storage.getEvents().map { it.hashString })
        assertEquals(listOf(hexOf(3)), storage.getInternalTransactions().map { it.hashString })
    }

    @Test
    fun rescanHistory_rejectedAtTheInternalPosition_ordinarySyncLosesNoTransfer() = runTest {
        givenRejectedTransactionAtTheInternalPosition()

        rescanner().rescanHistory()

        assertRejectedAndOrdinarySyncGoesOn()
    }

    @Test
    fun rescanHistory_listedEmptyInput_replacesWrongInput() = runTest {
        givenSyncedHistory(transaction(1, 10).copy(input = byteArrayOf(1, 2, 3, 4)))
        explorer.transactions += transactionRow(1, 10, input = "0x")

        rescanner().rescanHistory()

        assertArrayEquals(ByteArray(0), stored(1).input)
        assertEquals(setOf(TransactionTag.EVM_COIN, TransactionTag.EVM_COIN_INCOMING, TransactionTag.INCOMING, "from_${other.hex}"), tags(1))
    }

    @Test
    fun rescanHistory_tokenListWithoutInput_keepsStoredInput() = runTest {
        givenSyncedHistory(transaction(1, 10).copy(input = byteArrayOf(1, 2, 3, 4)))
        explorer.tokenTransfers += tokenRow(1, 10)

        rescanner().rescanHistory()

        assertArrayEquals(byteArrayOf(1, 2, 3, 4), stored(1).input)
    }

    @Test
    fun rescanHistory_wrongEventNextToRightOne_leavesOnlyListedEvent() = runTest {
        givenSyncedHistory(transaction(1, 10), transaction(2, 11))
        eip20Storage.save(listOf(event(1, 10, value = 7), event(1, 10, value = 0), event(1, 10, value = 5).withDecimals(18), event(2, 11)))
        explorer.tokenTransfers += tokenRow(1, 10, value = 5)

        rescanner().rescanHistory()

        val events = eip20Storage.getEventsByHashes(listOf(hash(1)))
        assertEquals(listOf(BigInteger.valueOf(5) to 6), events.map { it.value to it.tokenDecimal })
        assertEquals("an empty list proves nothing", 1, eip20Storage.getEventsByHashes(listOf(hash(2))).size)
    }

    @Test
    fun rescanHistory_duplicatedInternalTransaction_leavesListedSet() = runTest {
        givenSyncedHistory(transaction(1, 10), transaction(2, 11))
        storage.saveInternalTransactions(listOf(internal(1, 10, "0"), internal(1, 10, "0_1"), internal(2, 11, "0")))
        explorer.internalTransfers += internalRow(1, 10, "0")

        rescanner().rescanHistory()

        assertEquals(setOf(hexOf(1) to "0", hexOf(2) to "0"), storage.getInternalTransactions().map { it.hashString to it.traceId }.toSet())
    }

    @Test
    fun rescanHistory_contractCreationRow_isIgnoredWithoutBlockingTheHash() = runTest {
        givenSyncedHistory(transaction(1, 10))
        storage.saveInternalTransactions(listOf(internal(1, 10, "0", value = 1)))
        explorer.internalTransfers += internalRow(1, 10, "3", value = 2)
        explorer.internalTransfers += internalRow(1, 10, "4") + ("to" to "")

        rescanner().rescanHistory()

        assertEquals(listOf(BigInteger.TWO), storage.getInternalTransactions().map { it.value })
    }

    @Test
    fun rescanHistory_unreadableRow_leavesWholeTransactionAsItWas() = runTest {
        givenSyncedHistory(transaction(1, 10), transaction(2, 11))
        eip20Storage.save(listOf(event(1, 10, value = 7), event(2, 11, value = 7)))
        explorer.tokenTransfers += tokenRow(1, 10, value = 5)
        explorer.tokenTransfers += tokenRow(1, 10, value = 6) + ("tokenDecimal" to "unknown")
        explorer.tokenTransfers += tokenRow(2, 11, value = 5)

        rescanner().rescanHistory()

        assertEquals(listOf(7, 5), eip20Storage.getEvents().sortedBy { it.blockNumber }.map { it.value.toInt() })
    }

    @Test
    fun rescanHistory_changedInternalTransactions_giveTagsOfTheNewSet() = runTest {
        givenSyncedHistory(contractCall(1, 10), contractCall(2, 10))
        storage.saveInternalTransactions(listOf(internal(1, 10, "0"), internal(2, 10, "0")))
        explorer.internalTransfers += internalRow(1, 10, "0") + mapOf("from" to user.hex, "to" to other.hex)

        rescanner().rescanHistory()

        assertTrue("${tags(1)}", TransactionTag.EVM_COIN_OUTGOING in tags(1) && TransactionTag.EVM_COIN_INCOMING !in tags(1))
    }

    @Test
    fun rescanHistory_listWithoutInternalTransactions_givesTagsOfTheStoredOnes() = runTest {
        givenSyncedHistory(contractCall(1, 10))
        storage.saveInternalTransactions(listOf(internal(1, 10, "0")))
        explorer.tokenTransfers += tokenRow(1, 10)

        rescanner().rescanHistory()

        assertTrue("${tags(1)}", TransactionTag.EVM_COIN_INCOMING in tags(1))
    }

    @Test
    fun rescanHistory_wrongTag_isRemoved() = runTest {
        givenSyncedHistory(transaction(1, 10))
        storage.saveTags(listOf(TransactionTag(TransactionTag.SWAP, hash(1)), TransactionTag(TransactionTag.OUTGOING, hash(1))))
        explorer.transactions += transactionRow(1, 10)

        rescanner().rescanHistory()

        assertEquals(setOf(TransactionTag.EVM_COIN, TransactionTag.EVM_COIN_INCOMING, TransactionTag.INCOMING, "from_${other.hex}"), tags(1))
    }

    // endregion

    // region history: bounds and pages

    @Test
    fun rescanHistory_missedTransactionInsideRange_isAdded() = runTest {
        givenSyncedHistory(transaction(1, 10), transaction(3, 20))
        explorer.transactions += listOf(transactionRow(1, 10), transactionRow(2, 15), transactionRow(3, 20))

        rescanner().rescanHistory()

        assertEquals(10L, stored(1).blockNumber)
        assertEquals(15L, stored(2).blockNumber)
        assertTrue(tags(2).contains(TransactionTag.INCOMING))
    }

    @Test
    fun rescanHistory_rowsOutsideTheBounds_areNotWritten() = runTest {
        givenSyncedHistory(transaction(5, 10), lastTransactionBlock = 20, lastTokenBlock = 30)
        storage.saveInternalTransactions(listOf(internal(5, 15, "0")))
        explorer.transactions += listOf(transactionRow(1, 9), transactionRow(2, 20), transactionRow(3, 21))
        explorer.tokenTransfers += listOf(tokenRow(11, 9), tokenRow(12, 30), tokenRow(13, 31))
        explorer.internalTransfers += listOf(internalRow(21, 9, "0"), internalRow(22, 15, "0"), internalRow(23, 16, "0"))

        rescanner().rescanHistory()

        assertEquals(setOf(2, 5, 12, 22).map(::hexOf).toSet(), storage.getTransactionsAfter(null).map { it.hashString }.toSet())
        assertEquals(listOf(hexOf(12)), eip20Storage.getEvents().map { it.hashString })
        assertEquals(setOf(hexOf(5), hexOf(22)), storage.getInternalTransactions().map { it.hashString }.toSet())
        assertEquals(20L, syncerStateStorage.get(EthereumTransactionSyncer.SyncerId)?.lastBlockNumber)
        assertEquals(30L, eip20Storage.getLastScannedBlock())
        assertEquals(15L, storage.getLastInternalTransaction()?.blockNumber)
    }

    @Test
    fun rescanHistory_explorerIgnoresTheBounds_rowsOutsideAreNotWritten() = runTest {
        givenSyncedHistory(transaction(2, 10))
        explorer.honoursBounds = false
        explorer.transactions += listOf(transactionRow(1, 9), transactionRow(3, 11))

        rescanner().rescanHistory()

        assertEquals(listOf(hexOf(2)), storage.getTransactionsAfter(null).map { it.hashString })
    }

    @Test
    fun rescanHistory_listNeverSynced_isNotRequested() = runTest {
        storage.save(listOf(transaction(1, 10)))

        rescanner().rescanHistory()

        assertEquals(emptyList<FakeExplorer.Request>(), explorer.requests.toList())
    }

    @Test
    fun rescanHistory_emptyStorage_finishesWithoutRequests() = runTest {
        givenSyncedHistory(lastTransactionBlock = 20, lastTokenBlock = 20)

        rescanner().rescanHistory()

        assertEquals(emptyList<FakeExplorer.Request>(), explorer.requests.toList())
    }

    @Test
    fun rescanHistory_pageEndsInsideBlock_losesNoTransfer() = runTest {
        // With three rows a page, every page but the last one ends in the middle of a block.
        givenSyncedHistory(transaction(1, 10), lastTransactionBlock = 14)
        val blocks = listOf(10, 11, 11, 12, 12, 13, 13, 14)
        blocks.forEachIndexed { index, block -> explorer.transactions += transactionRow(index + 1, block.toLong()) }

        rescanner().rescanHistory()

        assertEquals((1..blocks.size).map(::hexOf).toSet(), storage.getTransactionsAfter(null).map { it.hashString }.toSet())
        val requests = explorer.requests.filter { it.action == "txlist" }
        assertEquals(listOf<Long?>(14, 13, 12, 11, 10), requests.map { it.endBlock })
        assertTrue(requests.all { it.startBlock == 10L && it.sort == "desc" })
    }

    @Test
    fun rescanHistory_transactionSplitByPage_keepsAllItsEvents() = runTest {
        givenSyncedHistory(transaction(1, 10), transaction(2, 11), lastTokenBlock = 11)
        eip20Storage.save(listOf(event(1, 10, value = 1), event(1, 10, value = 2)))
        explorer.tokenTransfers += listOf(tokenRow(1, 10, value = 1), tokenRow(1, 10, value = 2), tokenRow(2, 11, value = 3), tokenRow(2, 11, value = 4))

        rescanner().rescanHistory()

        assertEquals(listOf(1, 2, 3, 4), eip20Storage.getEvents().map { it.value.toInt() }.sorted())
    }

    @Test
    fun rescanHistory_blockFillsWholePage_isSkippedAndWalkGoesOn() = runTest {
        givenSyncedHistory(transaction(1, 10), lastTransactionBlock = 12)
        explorer.transactions += transactionRow(1, 10, value = 77)
        (2..4).forEach { explorer.transactions += transactionRow(it, 11) }
        explorer.transactions += transactionRow(5, 12)

        rescanner().rescanHistory()

        assertEquals(setOf(hexOf(1), hexOf(5)), storage.getTransactionsAfter(null).map { it.hashString }.toSet())
        assertEquals(BigInteger.valueOf(77), stored(1).value)
    }

    // endregion

    // region history: failures

    @Test
    fun rescanHistory_secondPageFails_keepsFirstPageAndRest() = runTest {
        givenFourBlocksStoredAsFailed()
        explorer.failsOn = { it.endBlock != 13L }

        val error = errorOf { rescanner().rescanHistory() }

        assertNotNull(error)
        assertEquals(listOf(true, true, false, false), (1..4).map { stored(it).isFailed })
    }

    @Test
    fun rescanHistory_secondPageFails_nextSourceStartsFromTheBeginning() = runTest {
        givenFourBlocksStoredAsFailed()
        explorer.failsOn = { it.endBlock != 13L }
        fallbackExplorer.transactions += explorer.transactions

        rescanner(withFallback = true).rescanHistory()

        assertEquals(listOf(false, false, false, false), (1..4).map { stored(it).isFailed })
        assertEquals(13L, fallbackExplorer.requests.first().endBlock)
    }

    @Test
    fun rescanHistory_storageFails_doesNotBlameTheExplorer() = runTest {
        givenFourBlocksStoredAsFailed()
        fallbackExplorer.transactions += explorer.transactions
        decorationFails = true

        val error = errorOf { rescanner(withFallback = true).rescanHistory() }

        assertEquals("decoration failed", error?.message)
        assertEquals(1, explorer.requests.size)
        assertEquals(0, fallbackExplorer.requests.size)
    }

    @Test
    fun rescanHistory_rowWithoutReadableHash_switchesSource() = runTest {
        givenSyncedHistory(transaction(1, 10).copy(isFailed = true))
        explorer.transactions += transactionRow(1, 10) + ("hash" to "")
        fallbackExplorer.transactions += transactionRow(1, 10)

        rescanner(withFallback = true).rescanHistory()

        assertFalse(stored(1).isFailed)
    }

    @Test
    fun rescanHistory_hashOfWrongLength_failsWithoutWriting() = runTest {
        givenSyncedHistory(transaction(1, 10))
        listOf("0x12", hexOf(1) + "01").forEach { wrongHash ->
            explorer.transactions.clear()
            explorer.transactions += transactionRow(1, 10) + ("hash" to wrongHash)

            assertNotNull(wrongHash, errorOf { rescanner().rescanHistory() })
            assertEquals(wrongHash, listOf(hexOf(1)), storage.getTransactionsAfter(null).map { it.hashString })
        }
    }

    @Test
    fun rescanHistory_cancelledBetweenPages_stopsWithoutTryingNextSource() = runTest {
        givenFourBlocksStoredAsFailed()
        fallbackExplorer.transactions += explorer.transactions
        lateinit var pass: Job
        explorer.failsOn = { request ->
            if (request.endBlock != 13L) pass.cancel()
            false
        }
        val rescanner = rescanner(withFallback = true)

        pass = launch(Dispatchers.IO, start = CoroutineStart.LAZY) { rescanner.rescanHistory() }
        pass.start()
        pass.join()

        assertTrue(pass.isCancelled)
        assertEquals(listOf(true, true, false, false), (1..4).map { stored(it).isFailed })
        assertEquals(0, fallbackExplorer.requests.size)
    }

    // endregion

    // region ordinary sync next to a rescan

    @Test
    fun rescanHistory_thenOrdinarySync_requestsSameBlocksAndAddsNewTransfers() = runTest {
        explorer.transactions += listOf(transactionRow(1, 10), transactionRow(2, 12))
        explorer.internalTransfers += listOf(internalRow(1, 10, "0"), internalRow(3, 11, "0"))
        syncOrdinarily()
        explorer.internalTransfers += listOf(internalRow(4, 11, "0"), internalRow(5, 13, "0"))
        explorer.transactions += transactionRow(6, 14)

        rescanner().rescanHistory()
        explorer.requests.clear()
        syncOrdinarily()

        assertEquals(setOf("txlist" to 13L, "txlistinternal" to 11L), explorer.requests.map { it.action to it.startBlock }.toSet())
        assertEquals(listOf(1, 2, 3, 4, 5, 6).map(::hexOf).toSet(), storage.getTransactionsAfter(null).map { it.hashString }.toSet())
        assertEquals(setOf(1, 3, 4, 5).map(::hexOf).toSet(), storage.getInternalTransactions().map { it.hashString }.toSet())
    }

    @Test
    fun rescanHistory_otherExplorerNumbersTracesDifferently_ordinarySyncAddsNoDuplicate() = runTest {
        explorer.transactions += transactionRow(1, 10)
        explorer.internalTransfers += listOf(internalRow(1, 10, "0_1"), internalRow(1, 10, "0_2"))
        syncOrdinarily()
        explorer.failsOn = { it.endBlock != null }
        fallbackExplorer.transactions += explorer.transactions
        fallbackExplorer.internalTransfers += listOf(internalRow(1, 10, "5"), internalRow(1, 10, "6"))

        rescanner(withFallback = true).rescanHistory()
        syncOrdinarily()

        assertEquals(setOf("0_1", "0_2"), storage.getInternalTransactions().map { it.traceId }.toSet())
    }

    @Test
    fun rescanTransaction_aboveInternalPosition_ordinarySyncLosesNoTransfer() = runTest {
        explorer.transactions += listOf(transactionRow(1, 10), transactionRow(2, 20))
        explorer.internalTransfers += internalRow(1, 10, "0")
        syncOrdinarily()
        // Indexed by the explorer only now, the second one between the position and the rescanned block.
        explorer.internalTransfers += listOf(internalRow(2, 20, "0"), internalRow(3, 15, "0"))
        givenReceipt(2, 20)

        val error = errorOf { rescanner().rescanTransaction(hash(2)) }
        assertTrue("$error", error is TransactionRescanner.IncompleteDataException)
        assertEquals(10L, storage.getLastInternalTransaction()?.blockNumber)

        syncOrdinarily()
        assertEquals(setOf(1, 2, 3).map(::hexOf).toSet(), storage.getInternalTransactions().map { it.hashString }.toSet())
        assertNotNull(rescanner().rescanTransaction(hash(2)))
    }

    @Test
    fun handle_afterRescanSupport_stillMergesWithStoredRow() = runTest {
        manager.handle(listOf(transaction(1, 10).copy(isFailed = true, input = byteArrayOf(1, 2, 3, 4))))

        manager.handle(listOf(transaction(1, 10).copy(isFailed = false, input = ByteArray(0))))

        assertTrue(stored(1).isFailed)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), stored(1).input)
    }

    // endregion

    // region one transaction

    @Test
    fun rescanTransaction_unknownHash_returnsNullWithoutRequests() = runTest {
        givenSyncedHistory(transaction(1, 10))

        assertNull(rescanner().rescanTransaction(hash(2)))

        assertEquals(0, explorer.requests.size)
    }

    @Test
    fun rescanTransaction_sameData_reportsNoChange() = runTest {
        givenRescannedTransaction()

        val result = requireNotNull(rescanner().rescanTransaction(hash(1)))

        assertFalse(result.changed)
        assertArrayEquals(hash(1), result.transaction.transaction.hash)
        assertTrue(explorer.requests.takeLast(3).all { it.startBlock == 10L && it.endBlock == 10L })
    }

    @Test
    fun rescanTransaction_anyStoredPartDiffers_reportsChange() = runTest {
        givenRescannedTransaction()
        val right = stored(1)
        val breakages = mapOf<String, suspend () -> Unit>(
            "status" to { storage.save(listOf(right.copy(isFailed = true))) },
            "value" to { storage.save(listOf(right.copy(value = BigInteger.TEN))) },
            "input" to { storage.save(listOf(right.copy(input = byteArrayOf(1, 2, 3, 4)))) },
            "token decimals" to { eip20Storage.save(listOf(event(1, 10).withDecimals(18))) },
            "extra event" to { eip20Storage.save(listOf(event(1, 10, value = 99))) },
            "internal duplicate" to { storage.saveInternalTransactions(listOf(internal(1, 10, "copy"))) },
            "tag" to { storage.saveTags(listOf(TransactionTag(TransactionTag.SWAP, hash(1)))) }
        )

        breakages.forEach { (part, breakIt) ->
            breakIt()
            assertEquals(part, true, rescanner().rescanTransaction(hash(1))?.changed)
            assertEquals("$part repaired", false, rescanner().rescanTransaction(hash(1))?.changed)
        }
    }

    @Test
    fun rescanTransaction_eventInNeitherListNorReceipt_isDeleted() = runTest {
        givenSyncedHistory(transaction(1, 10))
        eip20Storage.save(listOf(event(1, 10, value = 5), event(1, 10, value = 99)))
        explorer.transactions += transactionRow(1, 10)
        givenReceipt(1, 10, logs = listOf(transferLog(other, user, value = 5)))

        assertEquals(true, rescanner().rescanTransaction(hash(1))?.changed)

        assertEquals(listOf(5), eip20Storage.getEvents().map { it.value.toInt() })
    }

    @Test
    fun rescanTransaction_wrappedCoinDepositInReceipt_keepsItsEvent() = runTest {
        givenSyncedHistory(transaction(1, 10))
        eip20Storage.save(listOf(event(1, 10, from = zero)))
        explorer.transactions += transactionRow(1, 10)
        givenReceipt(1, 10, logs = listOf(log(listOf(DEPOSIT, word(user)), value = 5)))

        assertNotNull(rescanner().rescanTransaction(hash(1)))

        assertEquals(1, eip20Storage.getEvents().size)
    }

    @Test
    fun rescanTransaction_wrappedCoinWithdrawalInReceipt_keepsItsEvent() = runTest {
        givenSyncedHistory(transaction(1, 10))
        eip20Storage.save(listOf(event(1, 10, from = user, to = zero)))
        explorer.transactions += transactionRow(1, 10)
        givenReceipt(1, 10, logs = listOf(log(listOf(WITHDRAWAL, word(user)), value = 5)))

        assertNotNull(rescanner().rescanTransaction(hash(1)))

        assertEquals(1, eip20Storage.getEvents().size)
    }

    @Test
    fun rescanTransaction_receiptLogOfAnotherKind_doesNotProveStoredEvent() = runTest {
        givenSyncedHistory(transaction(1, 10))
        explorer.transactions += transactionRow(1, 10)
        val unproven = mapOf(
            "deposit by a withdrawal" to (event(1, 10, from = zero) to listOf(WITHDRAWAL, word(user))),
            "withdrawal by a deposit" to (event(1, 10, from = user, to = zero) to listOf(DEPOSIT, word(user))),
            "transfer by an approval" to (event(1, 10) to listOf(APPROVAL, word(other), word(user))),
            "transfer to the wallet by a deposit" to (event(1, 10) to listOf(DEPOSIT, word(user))),
            "transfer from the sender by a withdrawal" to (event(1, 10) to listOf(WITHDRAWAL, word(other)))
        )

        unproven.forEach { (case, eventAndTopics) ->
            val (event, topics) = eventAndTopics
            eip20Storage.save(listOf(event))
            givenReceipt(1, 10, logs = listOf(log(topics, value = 5)))

            assertEquals(case, true, rescanner().rescanTransaction(hash(1))?.changed)
            assertEquals(case, 0, eip20Storage.getEvents().size)
        }
    }

    @Test
    fun rescanTransaction_nftLogWithZeroTokenId_doesNotProveZeroValueEvent() = runTest {
        givenSyncedHistory(transaction(1, 10))
        eip20Storage.save(listOf(event(1, 10, value = 0)))
        explorer.transactions += transactionRow(1, 10)
        givenReceipt(1, 10, logs = listOf(log(listOf(TRANSFER, word(other), word(user), word(zero)), value = null)))

        assertEquals(true, rescanner().rescanTransaction(hash(1))?.changed)

        assertEquals(0, eip20Storage.getEvents().size)
    }

    @Test
    fun rescanTransaction_listedEmptyInputNextToInternalTransfer_staysEmpty() = runTest {
        givenSyncedHistory(transaction(1, 10))
        storage.saveInternalTransactions(listOf(internal(1, 10, "0")))
        explorer.transactions += transactionRow(1, 10, input = "0x")
        explorer.internalTransfers += internalRow(1, 10, "0")
        givenReceipt(1, 10)

        assertNotNull(rescanner().rescanTransaction(hash(1)))

        assertArrayEquals(ByteArray(0), stored(1).input)
    }

    @Test
    fun rescanTransaction_storedInternalTransactionsNotListed_failsAndKeepsThem() = runTest {
        givenSyncedHistory(transaction(1, 10).copy(value = BigInteger.TEN))
        storage.saveInternalTransactions(listOf(internal(1, 10, "0")))
        explorer.transactions += transactionRow(1, 10)
        givenReceipt(1, 10)

        val error = errorOf { rescanner().rescanTransaction(hash(1)) }

        assertTrue("$error", error is TransactionRescanner.IncompleteDataException)
        assertEquals(1, storage.getInternalTransactions().size)
        assertEquals(BigInteger.TEN, stored(1).value)
    }

    @Test
    fun rescanTransaction_rejectedAtTheInternalPosition_ordinarySyncLosesNoTransfer() = runTest {
        givenRejectedTransactionAtTheInternalPosition()
        givenReceipt(1, 10, status = 0)

        assertEquals(true, rescanner().rescanTransaction(hash(1))?.changed)

        assertRejectedAndOrdinarySyncGoesOn()
    }

    @Test
    fun rescanTransaction_storedWithoutBlock_failsWithoutRequests() = runTest {
        storage.save(listOf(transaction(1, 10).copy(blockNumber = null)))
        explorer.transactions += transactionRow(1, 10)
        givenReceipt(1, 10)

        val error = errorOf { rescanner().rescanTransaction(hash(1)) }

        assertTrue("$error", error is TransactionRescanner.IncompleteDataException)
        assertNull(stored(1).blockNumber)
        assertEquals(0, explorer.requests.size)
        verify(exactly = 0) { blockchain.getTransactionReceipt(any()) }
    }

    @Test
    fun rescanTransaction_receiptStatus_winsOverListedOne() = runTest {
        givenSyncedHistory(transaction(1, 10))
        eip20Storage.save(listOf(event(1, 10)))
        explorer.transactions += transactionRow(1, 10, status = "1")
        explorer.tokenTransfers += tokenRow(1, 10)
        givenReceipt(1, 10, status = 0)

        assertEquals(true, rescanner().rescanTransaction(hash(1))?.changed)

        assertTrue(stored(1).isFailed)
        assertEquals(0, eip20Storage.getEvents().size)
    }

    @Test
    fun rescanTransaction_receiptWithoutStatus_usesListedOneThenStoredOne() = runTest {
        givenSyncedHistory(transaction(1, 10), transaction(2, 11).copy(isFailed = true))
        explorer.transactions += transactionRow(1, 10, status = null, isError = "1")
        explorer.transactions += transactionRow(2, 11, status = null, isError = null)
        givenReceipt(1, 10, status = null)
        givenReceipt(2, 11, status = null)

        rescanner().rescanTransaction(hash(1))
        rescanner().rescanTransaction(hash(2))

        assertTrue(stored(1).isFailed)
        assertTrue(stored(2).isFailed)
    }

    @Test
    fun rescanTransaction_noReceipt_failsAndKeepsRecord() = runTest {
        givenSyncedHistory(transaction(1, 10).copy(isFailed = true))
        explorer.transactions += transactionRow(1, 10)
        every { blockchain.getTransactionReceipt(any()) } returns Single.error(IllegalStateException("no receipt"))

        assertNotNull(errorOf { rescanner().rescanTransaction(hash(1)) })

        assertTrue(stored(1).isFailed)
    }

    @Test
    fun rescanTransaction_notListed_failsAndKeepsRecord() = runTest {
        givenSyncedHistory(transaction(1, 10).copy(isFailed = true))
        explorer.transactions += transactionRow(2, 10)
        givenReceipt(1, 10)

        val error = errorOf { rescanner().rescanTransaction(hash(1)) }

        assertTrue("$error", error is TransactionRescanner.IncompleteDataException)
        assertTrue(stored(1).isFailed)
        assertEquals("a neighbour in the block is not written", 1, storage.getTransactionsAfter(null).size)
    }

    @Test
    fun rescanTransaction_unreadableRowOfItsOwn_triesNextSourceThenFails() = runTest {
        givenSyncedHistory(transaction(1, 10))
        val unreadable = tokenRow(1, 10) + ("value" to "")
        explorer.transactions += transactionRow(1, 10)
        explorer.tokenTransfers += unreadable
        fallbackExplorer.tokenTransfers += tokenRow(1, 10)
        givenReceipt(1, 10)

        assertNotNull(rescanner(withFallback = true).rescanTransaction(hash(1)))
        assertEquals(1, eip20Storage.getEvents().size)

        fallbackExplorer.tokenTransfers.clear()
        fallbackExplorer.tokenTransfers += unreadable
        assertNotNull(errorOf { rescanner(withFallback = true).rescanTransaction(hash(1)) })
        assertEquals(1, eip20Storage.getEvents().size)
    }

    @Test
    fun rescanTransaction_unreadableRowOfNeighbour_doesNotMatter() = runTest {
        givenSyncedHistory(transaction(1, 10))
        explorer.transactions += listOf(transactionRow(1, 10), transactionRow(2, 10) + ("value" to ""))
        givenReceipt(1, 10)

        assertNotNull(rescanner().rescanTransaction(hash(1)))
    }

    @Test
    fun rescanTransaction_blockFillsWholePage_fails() = runTest {
        givenSyncedHistory(transaction(1, 10))
        (1..PAGE_SIZE).forEach { explorer.transactions += transactionRow(it, 10) }
        givenReceipt(1, 10)

        assertNotNull(errorOf { rescanner().rescanTransaction(hash(1)) })
    }

    // endregion

    // region signals

    @Test
    fun rescan_whenWritten_signalsOnlyRescannedFlow() = runTest {
        givenRescannedTransaction()
        val ordinary = manager.fullTransactionsAsync.test()
        val ordinaryByTags = manager.getFullTransactionsFlowable(emptyList()).test()
        val rescanner = rescanner()
        val signals = mutableListOf<Unit>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rescanner.rescannedFlow.toList(signals) }

        rescanner.rescanHistory()
        testScheduler.runCurrent()
        assertEquals(1, signals.size)

        rescanner.rescanTransaction(hash(1))
        testScheduler.runCurrent()
        assertEquals(2, signals.size)

        explorer.failsOn = { it.action == "txlist" }
        assertNotNull(errorOf { rescanner.rescanHistory() })
        testScheduler.runCurrent()
        assertEquals("a failed pass that wrote something", 3, signals.size)

        explorer.failsOn = { true }
        assertNotNull(errorOf { rescanner.rescanHistory() })
        testScheduler.runCurrent()
        assertEquals("a failed pass that wrote nothing", 3, signals.size)

        ordinary.assertNoValues()
        ordinaryByTags.assertNoValues()
    }

    // endregion

    private fun rescanner(withFallback: Boolean = false): TransactionRescanner {
        val sources = listOfNotNull(
            FallbackTransactionProvider.Source("primary", explorer.provider()),
            FallbackTransactionProvider.Source("fallback", fallbackExplorer.provider()).takeIf { withFallback }
        )
        val provider = FallbackTransactionProvider(sources, Logger.withTag("test"))
        return TransactionRescanner(blockchain, provider, manager, storage, syncerStateStorage, eip20Storage)
    }

    private suspend fun syncOrdinarily() {
        val provider = explorer.provider()
        val syncers = listOf(
            EthereumTransactionSyncer(provider, syncerStateStorage, syncSourceStorage),
            InternalTransactionSyncer(provider, storage)
        )
        syncers.forEach { syncer ->
            val loaded = syncer.getTransactionsSingle().blockingGet()
            manager.handle(loaded.transactions, loaded.initial, loaded.internalTransactions)
            syncer.onTransactionsSaved(loaded.transactions)
        }
    }

    private suspend fun givenSyncedHistory(
        vararg transactions: Transaction,
        lastTransactionBlock: Long = transactions.maxOf { it.blockNumber ?: 0 },
        lastTokenBlock: Long = lastTransactionBlock
    ) {
        storage.save(transactions.toList())
        syncerStateStorage.save(TransactionSyncerState(EthereumTransactionSyncer.SyncerId, lastTransactionBlock))
        eip20Storage.saveSyncBlockInfo(lastTokenBlock, historicalMinScannedBlock = 0)
    }

    /** Three rows a page: the first page brings blocks 13 and 12, the second one 11 and 10. */
    private suspend fun givenFourBlocksStoredAsFailed() {
        (1..4).forEach { seed ->
            storage.save(listOf(transaction(seed, 9L + seed).copy(isFailed = true)))
            explorer.transactions += transactionRow(seed, 9L + seed)
        }
        syncerStateStorage.save(TransactionSyncerState(EthereumTransactionSyncer.SyncerId, 13))
    }

    /** A transaction with an event, an internal transfer and tags, all equal to what the explorer lists. */
    private suspend fun givenRescannedTransaction() {
        givenSyncedHistory(transaction(1, 10))
        storage.saveInternalTransactions(listOf(internal(1, 10, "0")))
        explorer.transactions += transactionRow(1, 10)
        explorer.internalTransfers += internalRow(1, 10, "0")
        explorer.tokenTransfers += tokenRow(1, 10)
        givenReceipt(1, 10, logs = listOf(transferLog(other, user, value = 5)))
        rescanner().rescanTransaction(hash(1))
    }

    /** The wrong internal transfer and event of the rejected transaction sit at the highest internal block. */
    private suspend fun givenRejectedTransactionAtTheInternalPosition() {
        givenSyncedHistory(transaction(1, 10), transaction(2, 5))
        storage.saveInternalTransactions(listOf(internal(1, 10, "0"), internal(2, 5, "0")))
        eip20Storage.save(listOf(event(1, 10)))
        explorer.transactions += transactionRow(1, 10, status = "0")
        explorer.internalTransfers += internalRow(2, 5, "0")
    }

    private suspend fun assertRejectedAndOrdinarySyncGoesOn() {
        assertTrue(stored(1).isFailed)
        assertEquals(0, eip20Storage.getEvents().size)
        assertEquals(listOf(hexOf(2)), storage.getInternalTransactions().map { it.hashString })

        explorer.internalTransfers += internalRow(3, 12, "0")
        explorer.requests.clear()
        syncOrdinarily()
        assertEquals(5L, explorer.requests.single { it.action == "txlistinternal" }.startBlock)
        assertEquals(setOf(hexOf(2), hexOf(3)), storage.getInternalTransactions().map { it.hashString }.toSet())
    }

    private fun givenReceipt(seed: Int, block: Long, status: Long? = 1, logs: List<TransactionLog> = emptyList()) {
        every { blockchain.getTransactionReceipt(match { it.contentEquals(hash(seed)) }) } returns Single.just(
            RpcTransactionReceipt(
                hash(seed), 0, hash(0), block, other, user, 1, GAS_USED, GAS_USED, null, logs, ByteArray(0), null, status
            )
        )
    }

    private fun transferLog(from: Address, to: Address, value: Long) =
        log(listOf(TRANSFER, word(from), word(to)), value)

    private fun log(topics: List<String>, value: Long?) = TransactionLog(
        hash(1), 0, 0, token, hash(0), 10, value?.toString(16)?.padStart(64, '0')?.hexStringToByteArray() ?: ByteArray(0), false, topics
    )

    private fun word(address: Address) = "0x" + address.raw.toRawHexString().padStart(64, '0')

    private suspend fun stored(seed: Int) = requireNotNull(storage.getTransaction(hash(seed)))
    private suspend fun tags(seed: Int) = storage.getTagNames(hash(seed)).toSet()

    private fun hash(seed: Int) = ByteArray(32) { seed.toByte() }
    private fun hexOf(seed: Int) = hash(seed).toHexString()

    private suspend fun errorOf(block: suspend () -> Any?): Throwable? = try {
        block()
        null
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        error
    }

    private fun transaction(seed: Int, block: Long) = Transaction(
        hash(seed), TIMESTAMP, false, block, 0, other, user, BigInteger.valueOf(3), ByteArray(0), 1, 2, gasLimit = GAS_LIMIT, gasUsed = GAS_USED
    )

    /** Its coin tags come from the internal transfers alone. */
    private fun contractCall(seed: Int, block: Long) =
        transaction(seed, block).copy(from = other, to = token, value = BigInteger.ZERO, input = byteArrayOf(1, 2, 3, 4))

    private fun internal(seed: Int, block: Long, traceId: String, value: Long = 1) =
        InternalTransaction(hash(seed), traceId, block, other, user, BigInteger.valueOf(value))

    private fun event(seed: Int, block: Long, value: Long = 5, from: Address = other, to: Address = user) =
        Eip20Event(hash(seed), block, token, from, to, BigInteger.valueOf(value), "Tether USD", "USDT", 6)

    private fun Eip20Event.withDecimals(decimals: Int) =
        Eip20Event(hash, blockNumber, contractAddress, from, to, value, tokenName, tokenSymbol, decimals)

    private fun baseRow(seed: Int, block: Long, value: Long) = mapOf(
        "hash" to hexOf(seed), "blockNumber" to "$block", "timeStamp" to "$TIMESTAMP",
        "from" to other.hex, "to" to user.hex, "value" to "$value"
    )

    private fun transactionRow(
        seed: Int,
        block: Long,
        value: Long = 3,
        input: String = "0x",
        gasUsed: Long = GAS_USED,
        status: String? = "1",
        isError: String? = status?.let { if (it == "0") "1" else "0" }
    ) = baseRow(seed, block, value) + mapOf(
        "nonce" to "1", "transactionIndex" to "0", "gas" to "$GAS_LIMIT", "gasPrice" to "2", "gasUsed" to "$gasUsed",
        "input" to input, "txreceipt_status" to status.orEmpty(), "isError" to isError.orEmpty()
    )

    private fun internalRow(seed: Int, block: Long, traceId: String, value: Long = 1) = baseRow(seed, block, value) + ("traceId" to traceId)

    private fun tokenRow(seed: Int, block: Long, value: Long = 5) = baseRow(seed, block, value) + mapOf(
        "nonce" to "1", "blockHash" to hexOf(0), "contractAddress" to token.hex, "tokenName" to "Tether USD", "tokenSymbol" to "USDT",
        "tokenDecimal" to "6", "transactionIndex" to "0", "gas" to "$GAS_LIMIT", "gasPrice" to "2", "gasUsed" to "$GAS_USED",
        "cumulativeGasUsed" to "$GAS_USED"
    )

    private companion object {
        const val PAGE_SIZE = 3
        const val TIMESTAMP = 1_000L
        const val GAS_LIMIT = 60_000L
        const val GAS_USED = 21_000L

        const val TRANSFER = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"
        const val APPROVAL = "0x8c5be1e5ebec7d5bd14f71427d1e84f3dd0314c0f7b2291e5b200ac8c7c3b925"
        const val DEPOSIT = "0xe1fffcc4923d04b559f4d29a8bfc6cda04eb5b0d3c460751c2402c5c5cc9109c"
        const val WITHDRAWAL = "0x7fcf532c15f0a6db0bd6d0e038bea71d30d808c7d98cb3bf7268a95bf5081b65"
    }
}
