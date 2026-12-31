package io.horizontalsystems.ethereumkit.transactionsyncers

import io.horizontalsystems.ethereumkit.core.ITransactionProvider
import io.horizontalsystems.ethereumkit.core.ITransactionStorage
import io.horizontalsystems.ethereumkit.core.toHexString
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.InternalTransaction
import io.horizontalsystems.ethereumkit.models.ProviderInternalTransaction
import io.horizontalsystems.ethereumkit.models.Transaction
import io.horizontalsystems.ethereumkit.models.TransactionTag
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.reactivex.Single
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.math.BigInteger

class InternalTransactionSyncerTest {

    private val address = Address("0x0000000000000000000000000000000000000001")

    private fun internalTx(hash: ByteArray, blockNumber: Long, traceId: String) =
        ProviderInternalTransaction(
            hash = hash,
            blockNumber = blockNumber,
            timestamp = 1000L,
            from = address,
            to = address,
            value = BigInteger.ONE,
            traceId = traceId
        )

    @Test
    fun getTransactionsSingle_storedCheckpoint_requestsFromThatBlockInclusive() {
        val storage = mockk<ITransactionStorage>()
        coEvery { storage.getLastInternalTransaction() } returns InternalTransaction(
            hash = ByteArray(32) { 1 }, traceId = "0", blockNumber = 50L, from = address, to = address, value = BigInteger.ONE
        )
        coEvery { storage.getInternalTransactionsByHashes(any()) } returns emptyList()

        val requestedBlock = slot<Long>()
        val provider = mockk<ITransactionProvider>()
        coEvery { provider.getInternalTransactions(capture(requestedBlock)) } returns Single.just(emptyList())

        InternalTransactionSyncer(provider, storage).getTransactionsSingle().blockingGet()

        assertEquals(50L, requestedBlock.captured)
    }

    @Test
    fun getTransactionsSingle_recordsAlreadyStored_areNotReturned() {
        val hash = ByteArray(32) { 1 }
        val stored = InternalTransaction(hash = hash, traceId = "0", blockNumber = 10L, from = address, to = address, value = BigInteger.ONE)
        val storage = mockk<ITransactionStorage>()
        coEvery { storage.getLastInternalTransaction() } returns stored
        coEvery { storage.getInternalTransactionsByHashes(any()) } returns listOf(stored)

        val provider = mockk<ITransactionProvider>()
        coEvery { provider.getInternalTransactions(10L) } returns Single.just(listOf(internalTx(hash, 10L, "0")))

        val loaded = InternalTransactionSyncer(provider, storage).getTransactionsSingle().blockingGet()

        assertEquals(emptyList<Transaction>(), loaded.transactions)
        assertEquals(emptyList<InternalTransaction>(), loaded.internalTransactions)
    }

    // The stored internal transactions are the position of this loader, so it must not move while fetching.
    @Test
    fun getTransactionsSingle_newRecords_returnsThemWithoutSaving() {
        val hash = ByteArray(32) { 1 }
        val storage = mockk<ITransactionStorage>()
        coEvery { storage.getLastInternalTransaction() } returns null
        coEvery { storage.getInternalTransactionsByHashes(any()) } returns emptyList()
        val provider = mockk<ITransactionProvider>()
        coEvery { provider.getInternalTransactions(0L) } returns Single.just(listOf(internalTx(hash, 10L, "0")))

        val loaded = InternalTransactionSyncer(provider, storage).getTransactionsSingle().blockingGet()

        assertEquals(listOf(hash.toHexString()), loaded.transactions.map { it.hashString })
        assertEquals(listOf(hash.toHexString() to "0"), loaded.internalTransactions.map { it.hashString to it.traceId })
        coVerify(exactly = 0) { storage.saveInternalTransactions(any()) }
    }

    @Test
    fun getTransactionsSingle_capSplitsBlock_nextRoundCompletesTheBlock() = runTest {
        val cap = 3
        val hashA = ByteArray(32) { 1 }
        val hashX = ByteArray(32) { 2 }
        val hashB = ByteArray(32) { 3 }
        val hashB2 = hashB.copyOf() // separate instance, same content as hashB

        val a = internalTx(hashA, 10L, "0")
        val x = internalTx(hashX, 10L, "0")
        val b1 = internalTx(hashB, 11L, "0")
        val b2 = internalTx(hashB2, 11L, "1")
        val c = internalTx(ByteArray(32) { 4 }, 12L, "0")
        val allTransactions = listOf(a, x, b1, b2, c)

        val provider = mockk<ITransactionProvider>()
        coEvery { provider.getInternalTransactions(any()) } answers {
            val startBlock = firstArg<Long>()
            Single.just(allTransactions.filter { it.blockNumber >= startBlock }.take(cap))
        }

        val storage = spyk(FakeInternalTransactionStorage())
        val syncer = InternalTransactionSyncer(provider, storage)

        storage.saveInternalTransactions(syncer.getTransactionsSingle().blockingGet().internalTransactions)

        val round2 = syncer.getTransactionsSingle().blockingGet()
        storage.saveInternalTransactions(round2.internalTransactions)
        assertEquals(listOf(hashB2, c.hash).map { it.toHexString() }, round2.transactions.map { it.hash.toHexString() })
        coVerify(exactly = 1) {
            storage.getInternalTransactionsByHashes(match { it.size == 1 && it[0].contentEquals(hashB) })
        }

        val (round3Transactions, _) = syncer.getTransactionsSingle().blockingGet()
        assertEquals(emptyList<Transaction>(), round3Transactions)

        val storedKeys = storage.getInternalTransactions().map { it.hashString to it.traceId }.toSet()
        assertEquals(
            setOf(
                hashA.toHexString() to "0",
                hashX.toHexString() to "0",
                hashB.toHexString() to "0",
                hashB.toHexString() to "1",
                c.hash.toHexString() to "0"
            ),
            storedKeys
        )
    }

    // An explorer outage (402/429) must stay invisible to the UI: empty history, green state.
    @Test
    fun getTransactionsSingle_providerFails_returnsEmptyAndDoesNotAdvanceState() {
        val storage = mockk<ITransactionStorage>()
        coEvery { storage.getLastInternalTransaction() } returns null
        val provider = mockk<ITransactionProvider>()
        coEvery { provider.getInternalTransactions(any()) } returns Single.error(IOException("HTTP 402"))

        val (transactions, initial) =
            InternalTransactionSyncer(provider, storage).getTransactionsSingle().blockingGet()

        assertEquals(emptyList<Transaction>(), transactions)
        assertTrue(initial)
        coVerify(exactly = 0) { storage.saveInternalTransactions(any()) }
    }

    private class FakeInternalTransactionStorage : ITransactionStorage {
        private val internalTransactions = mutableListOf<InternalTransaction>()

        override suspend fun getLastInternalTransaction(): InternalTransaction? =
            internalTransactions.maxByOrNull { it.blockNumber }

        override suspend fun getInternalTransactions(): List<InternalTransaction> = internalTransactions.toList()

        override suspend fun getInternalTransactionsByHashes(hashes: List<ByteArray>): List<InternalTransaction> =
            internalTransactions.filter { tx -> hashes.any { it.contentEquals(tx.hash) } }

        override suspend fun saveInternalTransactions(internalTransactions: List<InternalTransaction>) {
            internalTransactions.forEach { tx ->
                this.internalTransactions.removeAll { it.hash.contentEquals(tx.hash) && it.traceId == tx.traceId }
                this.internalTransactions.add(tx)
            }
        }

        override suspend fun <R> inTransaction(block: suspend () -> R): R = error("unused")
        override suspend fun getOldestBlockNumber(): Long? = error("unused")
        override suspend fun deleteInternalTransactions(hashes: List<ByteArray>) = error("unused")
        override suspend fun getTagNames(hash: ByteArray): List<String> = error("unused")
        override suspend fun deleteTags(hashes: List<ByteArray>) = error("unused")
        override suspend fun getTransactions(hashes: List<ByteArray>) = error("unused")
        override suspend fun getTransaction(hash: ByteArray) = error("unused")
        override suspend fun getTransactionsBefore(
            tags: List<List<String>>,
            hash: ByteArray?,
            limit: Int?,
            sinceTimestamp: Long?,
            untilTimestamp: Long?
        ) = error("unused")

        override suspend fun getOldestTransactionTimestamp(tags: List<List<String>>) = error("unused")
        override suspend fun save(transactions: List<Transaction>) = error("unused")
        override suspend fun getPendingTransactions() = error("unused")
        override suspend fun getPendingTransactions(tags: List<List<String>>) = error("unused")
        override suspend fun getNonPendingTransactionsByNonces(from: Address, pendingTransactionNonces: List<Long>) = error("unused")
        override suspend fun saveTags(tags: List<TransactionTag>) = error("unused")
        override suspend fun getDistinctTokenContractAddresses() = error("unused")
        override suspend fun getTransactionsAfter(hash: ByteArray?) = error("unused")
        override suspend fun getTransactionsWithUnknownType(account: Address, limit: Int) = error("unused")
        override suspend fun getAuthorizationCarriers() = error("unused")
    }
}
