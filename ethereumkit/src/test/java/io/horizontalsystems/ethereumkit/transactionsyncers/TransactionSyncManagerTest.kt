package io.horizontalsystems.ethereumkit.transactionsyncers

import co.touchlab.kermit.Logger as KermitLogger
import io.horizontalsystems.ethereumkit.core.AccountDelegationState
import io.horizontalsystems.ethereumkit.core.EthereumKit
import io.horizontalsystems.ethereumkit.core.IBlockchain
import io.horizontalsystems.ethereumkit.core.ITransactionProvider
import io.horizontalsystems.ethereumkit.core.ITransactionStorage
import io.horizontalsystems.ethereumkit.core.ITransactionSyncer
import io.horizontalsystems.ethereumkit.core.TransactionManager
import io.horizontalsystems.ethereumkit.decorations.DecorationManager
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.InternalTransaction
import io.horizontalsystems.ethereumkit.models.Transaction
import io.horizontalsystems.ethereumkit.models.TransactionTag
import io.reactivex.Single
import io.reactivex.plugins.RxJavaPlugins
import io.reactivex.schedulers.Schedulers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.math.BigInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TransactionSyncManagerTest {

    @Before
    fun setUp() {
        // The module's unit tests have no Android stubs, so a real log writer would hit android.util.Log.
        KermitLogger.setLogWriters(emptyList())
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
    }

    @After
    fun tearDown() {
        RxJavaPlugins.reset()
    }

    @Test
    fun sync_nativeAndTokenTransactionsWithSameHash_preservesNativeValue() = runTest {
        val hash = ByteArray(32) { it.toByte() }
        val nativeValue = BigInteger("1759231567651249")
        val storage = FakeTransactionStorage()
        val syncManager = TransactionSyncManager(transactionManager(storage), KermitLogger.withTag("Test"))
        syncManager.add(transactionSyncer(Transaction(hash, 1L, false, value = nativeValue)))
        syncManager.add(transactionSyncer(Transaction(hash, 1L, false, value = null)))
        syncAndAwait(syncManager)

        assertEquals(nativeValue, storage.getTransaction(hash)?.value)
    }

    @Test
    fun sync_nativeAndTokenSyncersWithSameHash_keepsNativeInput() = runTest {
        val hash = ByteArray(32) { it.toByte() }
        val nativeInput = byteArrayOf(1, 2, 3, 4)
        val storage = FakeTransactionStorage()
        val syncManager = TransactionSyncManager(transactionManager(storage), KermitLogger.withTag("Test"))
        syncManager.add(transactionSyncer(Transaction(hash, 1L, false, input = nativeInput)))
        syncManager.add(transactionSyncer(Transaction(hash, 1L, false, input = null)))
        syncAndAwait(syncManager)

        assertArrayEquals(nativeInput, storage.getTransaction(hash)?.input)
    }

    @Test
    fun sync_twoSyncersSameHashOneWithDelegation_keepsDelegationColumns() = runTest {
        val hash = ByteArray(32) { it.toByte() }
        val delegates = ByteArray(20) { 7 }
        val storage = FakeTransactionStorage()
        val syncManager = TransactionSyncManager(transactionManager(storage), KermitLogger.withTag("Test"))
        syncManager.add(transactionSyncer(Transaction(hash, 1L, false)))
        syncManager.add(transactionSyncer(Transaction(hash, 1L, false, type = 4, authorizationDelegates = delegates)))

        syncAndAwait(syncManager)

        assertEquals(4, storage.getTransaction(hash)?.type)
        assertArrayEquals(delegates, storage.getTransaction(hash)?.authorizationDelegates)
    }

    @Test
    fun handle_authoritativeNativeTransactionAfterResync_replacesCorruptedValue() = runTest {
        val hash = ByteArray(32) { it.toByte() }
        val corruptedValue = BigInteger.ONE
        val nativeValue = BigInteger("1759231567651249")
        val storage = FakeTransactionStorage()
        storage.save(listOf(Transaction(hash, 1L, false, value = corruptedValue)))

        transactionManager(storage).handle(
            listOf(Transaction(hash, 1L, false, value = nativeValue))
        )

        assertEquals(nativeValue, storage.getTransaction(hash)?.value)
    }

    @Test
    fun syncRpcOnly_runsOnlyRpcSyncers_andKeepsSyncState() = runTest {
        val hash = ByteArray(32) { it.toByte() }
        val storage = FakeTransactionStorage()
        val syncManager = TransactionSyncManager(transactionManager(storage), KermitLogger.withTag("Test"))
        val explorer = RecordingSyncer(requiresExplorer = true)
        val rpcOnly = RecordingSyncer(
            requiresExplorer = false,
            result = Single.just(Pair(listOf(Transaction(hash, 1L, false)), false))
        )
        syncManager.add(explorer)
        syncManager.add(rpcOnly)
        val states = syncManager.syncStateAsync.test()

        syncManager.syncRpcOnly()

        assertEquals(0, explorer.calls)
        assertEquals(1, rpcOnly.calls)
        assertNotNull(storage.getTransaction(hash))
        states.assertNoValues()
    }

    @Test
    fun syncRpcOnly_whileFullSyncing_isSkipped() {
        val syncManager = TransactionSyncManager(transactionManager(FakeTransactionStorage()), KermitLogger.withTag("Test"))
        val explorer = RecordingSyncer(requiresExplorer = true, result = Single.never())
        val rpcOnly = RecordingSyncer(requiresExplorer = false)
        syncManager.add(explorer)
        syncManager.add(rpcOnly)
        syncManager.sync()

        syncManager.syncRpcOnly()

        assertTrue(syncManager.syncState is EthereumKit.SyncState.Syncing)
        assertEquals(1, rpcOnly.calls) // the in-flight full sync already covers it
    }

    @Test
    fun syncRpcOnly_syncerFails_keepsSyncState() {
        val syncManager = TransactionSyncManager(transactionManager(FakeTransactionStorage()), KermitLogger.withTag("Test"))
        syncManager.add(
            RecordingSyncer(requiresExplorer = false, result = Single.error(IllegalStateException()))
        )
        val states = syncManager.syncStateAsync.test()

        syncManager.syncRpcOnly()

        states.assertNoValues()
        assertTrue(syncManager.syncState is EthereumKit.SyncState.NotSynced)
    }

    @Test
    fun onTokenBalanceChanged_notifiesEverySyncer_andRunsRpcOnlySyncers() {
        val syncManager = TransactionSyncManager(transactionManager(FakeTransactionStorage()), KermitLogger.withTag("Test"))
        val explorer = RecordingSyncer(requiresExplorer = true)
        val rpcOnly = RecordingSyncer(requiresExplorer = false)
        syncManager.add(explorer)
        syncManager.add(rpcOnly)
        val states = syncManager.syncStateAsync.test()

        syncManager.onTokenBalanceChanged()

        assertEquals(1, explorer.tokenBalanceChanges)
        assertEquals(1, rpcOnly.tokenBalanceChanges)
        assertEquals(0, explorer.calls)
        assertEquals(1, rpcOnly.calls)
        states.assertNoValues()
    }

    @Test
    fun onTokenBalanceChanged_fullSyncInFlight_doesNotStartRpcOnlyRun() {
        val syncManager = TransactionSyncManager(transactionManager(FakeTransactionStorage()), KermitLogger.withTag("Test"))
        val explorer = RecordingSyncer(requiresExplorer = true, result = Single.never())
        val rpcOnly = RecordingSyncer(requiresExplorer = false)
        syncManager.add(explorer)
        syncManager.add(rpcOnly)
        syncManager.sync()

        syncManager.onTokenBalanceChanged()

        assertEquals(1, rpcOnly.tokenBalanceChanges)
        assertEquals(1, rpcOnly.calls) // only the in-flight full sync's call
        assertTrue(syncManager.syncState is EthereumKit.SyncState.Syncing)
    }

    private class RecordingSyncer(
        override val requiresExplorer: Boolean,
        private val result: Single<Pair<List<Transaction>, Boolean>> =
            Single.just(Pair(emptyList(), false))
    ) : ITransactionSyncer {
        var calls = 0
            private set
        var tokenBalanceChanges = 0
            private set

        override fun getTransactionsSingle(): Single<Pair<List<Transaction>, Boolean>> {
            calls++
            return result
        }

        override fun onTokenBalanceChanged() {
            tokenBalanceChanges++
        }
    }

    private fun syncAndAwait(syncManager: TransactionSyncManager) {
        val synced = CountDownLatch(1)
        val disposable = syncManager.syncStateAsync.subscribe {
            if (it is EthereumKit.SyncState.Synced) {
                synced.countDown()
            }
        }
        try {
            syncManager.sync()
            assertTrue(synced.await(3, TimeUnit.SECONDS))
        } finally {
            disposable.dispose()
        }
    }

    private fun transactionSyncer(transaction: Transaction) = object : ITransactionSyncer {
        override fun getTransactionsSingle(): Single<Pair<List<Transaction>, Boolean>> =
            Single.just(Pair(listOf(transaction), false))
    }

    private fun transactionManager(storage: ITransactionStorage): TransactionManager {
        val address = Address("0x0000000000000000000000000000000000000001")
        return TransactionManager(
            address = address,
            storage = storage,
            decorationManager = DecorationManager(address, storage, AccountDelegationState()),
            blockchain = unusedProxy(IBlockchain::class.java),
            provider = unusedProxy(ITransactionProvider::class.java)
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> unusedProxy(type: Class<T>): T =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            error("Unexpected call to ${method.name}")
        } as T

    private class FakeTransactionStorage : ITransactionStorage {
        private val transactions = mutableListOf<Transaction>()

        override suspend fun <R> inTransaction(block: suspend () -> R): R = error("unused")
        override suspend fun getOldestBlockNumber(): Long? = error("unused")
        override suspend fun deleteInternalTransactions(hashes: List<ByteArray>) = error("unused")
        override suspend fun getTagNames(hash: ByteArray): List<String> = error("unused")
        override suspend fun deleteTags(hashes: List<ByteArray>) = error("unused")
        override suspend fun getTransactions(hashes: List<ByteArray>): List<Transaction> =
            transactions.filter { transaction ->
                hashes.any { it.contentEquals(transaction.hash) }
            }

        override suspend fun getTransaction(hash: ByteArray): Transaction? =
            transactions.firstOrNull { it.hash.contentEquals(hash) }

        override suspend fun getTransactionsBefore(
            tags: List<List<String>>,
            hash: ByteArray?,
            limit: Int?,
            sinceTimestamp: Long?,
            untilTimestamp: Long?
        ): List<Transaction> = emptyList()

        override suspend fun getOldestTransactionTimestamp(tags: List<List<String>>): Long? = null

        override suspend fun save(transactions: List<Transaction>) {
            transactions.forEach { transaction ->
                this.transactions.removeAll { it.hash.contentEquals(transaction.hash) }
                this.transactions.add(transaction)
            }
        }

        override suspend fun getPendingTransactions(): List<Transaction> = emptyList()
        override suspend fun getPendingTransactions(tags: List<List<String>>): List<Transaction> =
            emptyList()

        override suspend fun getNonPendingTransactionsByNonces(
            from: Address,
            pendingTransactionNonces: List<Long>
        ): List<Transaction> = emptyList()

        override suspend fun getLastInternalTransaction(): InternalTransaction? = null
        override suspend fun getInternalTransactions(): List<InternalTransaction> = emptyList()
        override suspend fun getInternalTransactionsByHashes(
            hashes: List<ByteArray>
        ): List<InternalTransaction> = emptyList()

        override suspend fun saveInternalTransactions(internalTransactions: List<InternalTransaction>) {}
        override suspend fun saveTags(tags: List<TransactionTag>) {}
        override suspend fun getDistinctTokenContractAddresses(): List<String> = emptyList()
        override suspend fun getTransactionsAfter(hash: ByteArray?): List<Transaction> =
            emptyList()
        override suspend fun getTransactionsWithUnknownType(account: Address, limit: Int): List<Transaction> =
            emptyList()
        override suspend fun getAuthorizationCarriers(): List<Transaction> = emptyList()
    }
}
