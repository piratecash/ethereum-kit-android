package io.horizontalsystems.erc20kit.core

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import co.touchlab.kermit.Logger
import io.horizontalsystems.erc20kit.events.TransferEventInstance
import io.horizontalsystems.ethereumkit.core.AccountDelegationState
import io.horizontalsystems.ethereumkit.core.EthereumKit
import io.horizontalsystems.ethereumkit.core.ITransactionProvider
import io.horizontalsystems.ethereumkit.core.TransactionManager
import io.horizontalsystems.ethereumkit.core.TransactionRescanner
import io.horizontalsystems.ethereumkit.core.storage.Eip20Database
import io.horizontalsystems.ethereumkit.core.storage.Eip20Storage
import io.horizontalsystems.ethereumkit.core.storage.TransactionDatabase
import io.horizontalsystems.ethereumkit.core.storage.TransactionStorage
import io.horizontalsystems.ethereumkit.core.storage.TransactionSyncerStateStorage
import io.horizontalsystems.ethereumkit.decorations.DecorationManager
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.Eip20Event
import io.horizontalsystems.ethereumkit.models.Transaction
import io.horizontalsystems.ethereumkit.models.TransactionTag
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.math.BigInteger

/** The token decorators of this module on top of a rescan, with real Room databases. */
@RunWith(RobolectricTestRunner::class)
class RescanIntegrationTest {

    private val userAddress = transferRecipientAddress
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val transactionDatabase = Room.inMemoryDatabaseBuilder(context, TransactionDatabase::class.java).build()
    private val eip20Database = Room.inMemoryDatabaseBuilder(context, Eip20Database::class.java).build()
    private val transactionStorage = TransactionStorage(transactionDatabase)
    private val eip20Storage = Eip20Storage(eip20Database)
    private val eventDecorator = Eip20EventDecorator(userAddress, eip20Storage, Logger)
    private val transactionProvider = mockk<ITransactionProvider>()
    private val transactionManager = TransactionManager(
        userAddress,
        transactionStorage,
        DecorationManager(userAddress, transactionStorage, AccountDelegationState()).apply {
            addEventDecorator(eventDecorator)
            addTransactionDecorator(Eip20TransactionDecorator(userAddress))
        },
        mockk(),
        mockk()
    )
    private val rescanner = TransactionRescanner(
        mockk(), transactionProvider, transactionManager, transactionStorage, TransactionSyncerStateStorage(transactionDatabase), eip20Storage
    )

    @Before
    fun setUp() {
        Logger.setLogWriters(emptyList())
    }

    @After
    fun tearDown() {
        transactionDatabase.close()
        eip20Database.close()
    }

    @Test
    fun rescanHistory_wrongDirectionStored_movesTransactionToTheRightTokenFilter() = runTest {
        val wrongEvent = event(testHash, from = userAddress, to = transferSenderAddress)
        transactionStorage.save(listOf(Transaction(testHash, 1000L, false, blockNumber = 100L)))
        transactionStorage.saveTags(listOf(TransactionTag(TransactionTag.tokenOutgoing(tokenContractAddress.hex), testHash)))
        eip20Storage.save(listOf(wrongEvent))
        eip20Storage.saveSyncBlockInfo(lastScannedBlock = 100L, historicalMinScannedBlock = 0L)
        every { transactionProvider.getTokenTransactionPages(100L, 100L, null) } returns flowOf(listOf(createTokenTransaction(100L)))

        rescanner.rescanHistory()

        val tags = transactionStorage.getTagNames(testHash)
        assertTrue("$tags", TransactionTag.tokenIncoming(tokenContractAddress.hex) in tags)
        assertTrue("$tags", TransactionTag.tokenOutgoing(tokenContractAddress.hex) !in tags)
    }

    @Test
    fun contractEventInstancesMap_byHashesAndByWholeTable_areEqual() = runTest {
        // Inserted against the key order, so a read through the index alone would reorder them.
        val transactions = (1..3).map { Transaction(hash(it), 1000L, false) }
        transactions.reversed().forEach { transaction ->
            eip20Storage.save((9 downTo 1).map { event(transaction.hash, value = it.toLong()) })
        }
        eip20Storage.save(listOf(event(hash(50))))

        val byHashes = eventDecorator.contractEventInstancesMap(transactions).mapValues { it.value.values() }
        val byWholeTable = eventDecorator.contractEventInstancesMap(transactions + (100..200).map { Transaction(hash(it), 1000L, false) })
            .filterKeys { key -> transactions.any { it.hashString == key } }
            .mapValues { it.value.values() }

        assertEquals(3, byHashes.size)
        assertEquals((9L downTo 1L).map(BigInteger::valueOf), byHashes.getValue(transactions.first().hashString))
        assertEquals(byWholeTable, byHashes)
    }

    private fun List<Any>.values() = map { (it as TransferEventInstance).value }

    private fun hash(seed: Int) = ByteArray(32) { seed.toByte() }

    private fun event(hash: ByteArray, from: Address = transferSenderAddress, to: Address = userAddress, value: Long = 1) =
        Eip20Event(hash, 100L, tokenContractAddress, from, to, BigInteger.valueOf(value), "Test", "TST", 18)

    companion object {
        init {
            // Registers the Keccak digest that event signatures need, as the app does.
            EthereumKit.init()
        }
    }
}
