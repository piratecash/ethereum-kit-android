package io.horizontalsystems.ethereumkit.core

import io.horizontalsystems.ethereumkit.decorations.DecorationManager
import io.horizontalsystems.ethereumkit.decorations.UnknownTransactionDecoration
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.InternalTransaction
import io.horizontalsystems.ethereumkit.models.Transaction
import io.horizontalsystems.ethereumkit.models.TransactionTag
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

class TransactionManagerTest {

    private val address = Address("0x9d6888ba1ea048dccac5c5f116e14d4713bc3673")
    private val contract = Address("0x0000000000000000000000000000000000000002")
    private val swapHash = ByteArray(32) { 1 }
    private val storage = InMemoryTransactionStorage()
    private val manager = TransactionManager(address, storage, DecorationManager(address, storage, AccountDelegationState()), mockk(), mockk())

    private fun pending(hash: ByteArray) = Transaction(hash, 1L, false, from = address, nonce = 998)
    private fun mined(hash: ByteArray) = Transaction(hash, 1L, false, blockNumber = 100, from = address, nonce = 998)

    @Test
    fun handle_sameTransactionConfirmedBetweenPendingReads_staysSuccessful() = runTest {
        // The swap is confirmed after this handle() listed it as pending; handle() itself is serialized.
        storage.beforeNextNonPendingRead = { storage.save(listOf(mined(swapHash))) }

        manager.handle(listOf(pending(swapHash)))

        val stored = requireNotNull(storage.getTransaction(swapHash))
        assertFalse(stored.isFailed)
        assertNull(stored.replacedWith)
    }

    @Test
    fun handle_otherTransactionMinedWithSameNonce_marksPendingReplaced() = runTest {
        val replacementHash = ByteArray(32) { 2 }
        manager.handle(listOf(pending(swapHash)))

        manager.handle(listOf(mined(replacementHash)))

        val stored = requireNotNull(storage.getTransaction(swapHash))
        assertTrue(stored.isFailed)
        assertArrayEquals(replacementHash, stored.replacedWith)
    }

    @Test
    fun handle_concurrentPartialAndCompleteRow_keepsCompleteFields() = runTest {
        val complete = Transaction(
            swapHash, 1L, false, blockNumber = 100, from = address, to = address,
            value = BigInteger.TEN, gasUsed = 21_000
        )
        val partial = Transaction(swapHash, 1L, false, blockNumber = 100)
        val secondHandleStarted = CompletableDeferred<Unit>()
        storage.afterNextTransactionsRead = { secondHandleStarted.await() }

        val partialHandle = async { manager.handle(listOf(partial)) }
        runCurrent()
        val completeHandle = async { manager.handle(listOf(complete)) }
        runCurrent()
        secondHandleStarted.complete(Unit)
        awaitAll(partialHandle, completeHandle)

        val stored = requireNotNull(storage.getTransaction(swapHash))
        assertEquals(address, stored.to)
        assertEquals(BigInteger.TEN, stored.value)
        assertEquals(21_000L, stored.gasUsed)
    }

    @Test
    fun handle_laterRowWithoutDelegationColumns_keepsStoredColumns() = runTest {
        val delegates = ByteArray(20) { 7 }
        manager.handle(listOf(mined(swapHash).copy(type = 4, authorizationDelegates = delegates)))

        manager.handle(listOf(mined(swapHash)))

        val stored = requireNotNull(storage.getTransaction(swapHash))
        assertEquals(4, stored.type)
        assertArrayEquals(delegates, stored.authorizationDelegates)
    }

    @Test
    fun handle_withInternalTransactions_tagsRowAndStoresThemLast() = runTest {
        manager.handle(listOf(contractCall()), internalTransactions = listOf(payout(traceId = "0")))

        assertEquals(listOf("rows", "tags", "internal transactions"), storage.writes)
        assertTrue(TransactionTag.EVM_COIN_INCOMING in storage.tags.map { it.name })
        assertEquals(listOf("0"), storage.getInternalTransactions().map { it.traceId })
    }

    @Test
    fun handle_savingRowsFails_storesNoInternalTransactions() = runTest {
        storage.failRows = true

        val failure = runCatching {
            manager.handle(listOf(contractCall()), internalTransactions = listOf(payout(traceId = "0")))
        }

        assertTrue(failure.isFailure)
        assertEquals(emptyList<InternalTransaction>(), storage.getInternalTransactions())
    }

    @Test
    fun handle_newInternalTransaction_keepsStoredOnesInDecoration() = runTest {
        storage.saveInternalTransactions(listOf(payout(traceId = "0")))

        val full = manager.handle(listOf(contractCall()), internalTransactions = listOf(payout(traceId = "1"))).single()

        val decoration = full.decoration as UnknownTransactionDecoration
        assertEquals(listOf("0", "1"), decoration.internalTransactions.map { it.traceId })
    }

    @Test
    fun handle_sameInternalTransactionTwice_publishesTheOneStorageKeeps() = runTest {
        val twice = listOf(payout(traceId = "0"), payout(traceId = "0", value = BigInteger.ONE))

        val full = manager.handle(listOf(contractCall()), internalTransactions = twice).single()

        val decoration = full.decoration as UnknownTransactionDecoration
        assertEquals(listOf(BigInteger.ONE), decoration.internalTransactions.map { it.value })
    }

    private fun contractCall() = Transaction(
        swapHash, 1L, false, blockNumber = 100, from = address, to = contract, value = BigInteger.ZERO, input = byteArrayOf(1, 2, 3, 4)
    )

    private fun payout(traceId: String, value: BigInteger = BigInteger.TEN) =
        InternalTransaction(swapHash, traceId, 100, from = contract, to = address, value = value)

    /** Mirrors the Room queries TransactionManager relies on; hashes compare by content like SQLite blobs. */
    private class InMemoryTransactionStorage : ITransactionStorage {
        private val rows = linkedMapOf<String, Transaction>()
        private val internalTransactions = mutableListOf<InternalTransaction>()
        val tags = mutableListOf<TransactionTag>()
        val writes = mutableListOf<String>()
        var failRows = false
        var beforeNextNonPendingRead: (suspend () -> Unit)? = null

        /** Suspends after the rows are read, as a Room read answers later with a snapshot. */
        var afterNextTransactionsRead: (suspend () -> Unit)? = null

        override suspend fun <R> inTransaction(block: suspend () -> R): R = error("unused")
        override suspend fun getOldestBlockNumber(): Long? = error("unused")
        override suspend fun deleteInternalTransactions(hashes: List<ByteArray>) = error("unused")
        override suspend fun getTagNames(hash: ByteArray): List<String> = error("unused")
        override suspend fun deleteTags(hashes: List<ByteArray>) = error("unused")
        override suspend fun getTransactions(hashes: List<ByteArray>): List<Transaction> {
            val snapshot = hashes.mapNotNull { rows[it.toHexString()]?.detached() }
            afterNextTransactionsRead?.also { afterNextTransactionsRead = null }?.invoke()
            return snapshot
        }
        override suspend fun getTransaction(hash: ByteArray) = rows[hash.toHexString()]?.detached()
        override suspend fun getTransactionsBefore(
            tags: List<List<String>>,
            hash: ByteArray?,
            limit: Int?,
            sinceTimestamp: Long?,
            untilTimestamp: Long?
        ) = emptyList<Transaction>()

        override suspend fun getOldestTransactionTimestamp(tags: List<List<String>>): Long? = null

        /** Room materializes a fresh blob per read, so no two rows may share a hash array. */
        private fun Transaction.detached() = copy(hash = hash.copyOf())

        override suspend fun save(transactions: List<Transaction>) {
            check(!failRows)
            writes += "rows"
            transactions.forEach { rows[it.hashString] = it.detached() }
        }

        override suspend fun getPendingTransactions() =
            rows.values.filter { it.blockNumber == null && !it.isFailed }.map { it.detached() }

        override suspend fun getPendingTransactions(tags: List<List<String>>) = getPendingTransactions()

        override suspend fun getNonPendingTransactionsByNonces(from: Address, pendingTransactionNonces: List<Long>): List<Transaction> {
            beforeNextNonPendingRead?.also { beforeNextNonPendingRead = null }?.invoke()
            return rows.values
                .filter { it.blockNumber != null && it.nonce in pendingTransactionNonces && it.from == from }
                .map { it.detached() }
        }

        override suspend fun getLastInternalTransaction(): InternalTransaction? = null
        override suspend fun getInternalTransactions() = internalTransactions.toList()
        override suspend fun getInternalTransactionsByHashes(hashes: List<ByteArray>) =
            internalTransactions.filter { stored -> hashes.any { it.contentEquals(stored.hash) } }

        override suspend fun saveInternalTransactions(internalTransactions: List<InternalTransaction>) {
            writes += "internal transactions"
            this.internalTransactions += internalTransactions
        }

        override suspend fun saveTags(tags: List<TransactionTag>) {
            writes += "tags"
            this.tags += tags
        }
        override suspend fun getDistinctTokenContractAddresses() = emptyList<String>()
        override suspend fun getTransactionsAfter(hash: ByteArray?) = emptyList<Transaction>()
        override suspend fun getTransactionsWithUnknownType(account: Address, limit: Int) = emptyList<Transaction>()
        override suspend fun getAuthorizationCarriers() = emptyList<Transaction>()
    }
}
