package io.horizontalsystems.ethereumkit.transactionsyncers

import io.horizontalsystems.ethereumkit.core.ITransactionProvider
import io.horizontalsystems.ethereumkit.core.storage.TransactionSyncSourceStorage
import io.horizontalsystems.ethereumkit.core.storage.TransactionSyncerStateStorage
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.ProviderTransaction
import io.horizontalsystems.ethereumkit.models.Transaction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.reactivex.Single
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.math.BigInteger

class EthereumTransactionSyncerTest {

    // An explorer outage (402/429) must stay invisible to the UI: empty history, green state.
    @Test
    fun getTransactionsSingle_providerFails_returnsEmptyAndDoesNotAdvanceState() {
        val storage = mockk<TransactionSyncerStateStorage>()
        coEvery { storage.get(EthereumTransactionSyncer.SyncerId) } returns null
        val syncSourceStorage = mockk<TransactionSyncSourceStorage>(relaxed = true)
        val provider = mockk<ITransactionProvider>()
        coEvery { provider.getTransactions(any()) } returns Single.error(IOException("HTTP 402"))

        val (transactions, initial) =
            EthereumTransactionSyncer(provider, storage, syncSourceStorage)
                .getTransactionsSingle()
                .blockingGet()

        assertEquals(emptyList<Transaction>(), transactions)
        assertTrue(initial)
        coVerify(exactly = 0) { storage.save(any()) }
        coVerify(exactly = 0) { syncSourceStorage.saveAll(any(), any()) }
    }

    @Test
    fun onTransactionsSaved_loadedRows_movesStateToHighestBlock() = runTest {
        val storage = mockk<TransactionSyncerStateStorage>(relaxed = true)
        coEvery { storage.get(EthereumTransactionSyncer.SyncerId) } returns null
        val provider = mockk<ITransactionProvider>()
        coEvery { provider.getTransactions(any()) } returns Single.just(listOf(row(7), row(9), row(8)))
        val syncer = EthereumTransactionSyncer(provider, storage, mockk(relaxed = true))

        val loaded = syncer.getTransactionsSingle().blockingGet()
        coVerify(exactly = 0) { storage.save(any()) }
        syncer.onTransactionsSaved(loaded.transactions)

        coVerify(exactly = 1) { storage.save(match { it.lastBlockNumber == 9L }) }
    }

    @Test
    fun onTransactionsSaved_noRows_keepsState() = runTest {
        val storage = mockk<TransactionSyncerStateStorage>(relaxed = true)

        EthereumTransactionSyncer(mockk(), storage, mockk()).onTransactionsSaved(emptyList())

        coVerify(exactly = 0) { storage.save(any()) }
    }

    private fun row(blockNumber: Long) = ProviderTransaction(
        blockNumber = blockNumber, timestamp = 1_000, hash = ByteArray(32) { blockNumber.toByte() }, nonce = 0,
        transactionIndex = 0, from = ADDRESS, to = ADDRESS, value = BigInteger.ONE, gasLimit = 21_000, gasPrice = 1,
        input = byteArrayOf()
    )

    private companion object {
        val ADDRESS = Address("0x0000000000000000000000000000000000000001")
    }
}
