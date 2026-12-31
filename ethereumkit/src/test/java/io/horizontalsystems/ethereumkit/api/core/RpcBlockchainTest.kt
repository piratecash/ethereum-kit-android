package io.horizontalsystems.ethereumkit.api.core

import io.horizontalsystems.ethereumkit.api.jsonrpc.GetTransactionByHashJsonRpc
import io.horizontalsystems.ethereumkit.api.jsonrpc.GetTransactionReceiptJsonRpc
import io.horizontalsystems.ethereumkit.api.jsonrpc.JsonRpc
import io.horizontalsystems.ethereumkit.api.jsonrpc.SendRawTransactionJsonRpc
import io.horizontalsystems.ethereumkit.api.jsonrpc.models.RpcTransaction
import io.horizontalsystems.ethereumkit.api.models.AccountState
import io.horizontalsystems.ethereumkit.core.EthereumKit.BroadcastUnconfirmed
import io.horizontalsystems.ethereumkit.core.IApiStorage
import io.horizontalsystems.ethereumkit.core.IBlockchainListener
import io.horizontalsystems.ethereumkit.core.TransactionBuilder
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.Transaction
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.reactivex.Single
import io.reactivex.observers.TestObserver
import io.reactivex.plugins.RxJavaPlugins
import io.reactivex.schedulers.Schedulers
import io.reactivex.schedulers.TestScheduler
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RpcBlockchainTest {
    private val storage = GatedApiStorage()
    private val listener = mockk<IBlockchainListener>(relaxed = true)
    private val syncer = mockk<IRpcSyncer>(relaxed = true)
    private val clock = TestScheduler()
    private val transaction = Transaction(hash = byteArrayOf(1, 2, 3), timestamp = 0, isFailed = false)
    private val transactionBuilder = mockk<TransactionBuilder> {
        every { transaction(any(), any()) } returns this@RpcBlockchainTest.transaction
        every { encode(any(), any()) } returns byteArrayOf(9)
    }
    private val blockchain = RpcBlockchain(
        Address("0x0000000000000000000000000000000000000001"), storage, syncer, transactionBuilder, mockk(relaxed = true)
    ).also { it.listener = listener }

    @Before
    fun setUp() {
        // The save resumes on the thread that opens the gate, so the test controls when it completes.
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        RxJavaPlugins.setComputationSchedulerHandler { clock }
    }

    @After
    fun tearDown() {
        RxJavaPlugins.reset()
    }

    @Test
    fun didUpdateLastBlockHeight_saveCompletesAfterStop_doesNotPublish() {
        blockchain.start()
        blockchain.didUpdateLastBlockHeight(HEIGHT)

        blockchain.stop()
        storage.saveGate.complete(Unit)

        verify(exactly = 0) { listener.onUpdateLastBlockHeight(any()) }
    }

    @Test
    fun didUpdateLastBlockHeight_afterRestart_publishesOnceSaved() {
        blockchain.start()
        blockchain.stop()
        blockchain.start()
        blockchain.didUpdateLastBlockHeight(HEIGHT)

        storage.saveGate.complete(Unit)

        verify(exactly = 1) { listener.onUpdateLastBlockHeight(HEIGHT) }
    }

    @Test
    fun send_alreadyKnown_returnsTransaction() {
        broadcastFails("already known")

        send().assertValue(transaction)
    }

    @Test
    fun send_alreadyKnownConcatenated_returnsTransaction() {
        broadcastFails("AlreadyKnown")

        send().assertValue(transaction)
    }

    @Test
    fun send_knownTransactionPhrase_returnsTransaction() {
        broadcastFails("Known transaction: 0abc")

        send().assertValue(transaction)
    }

    @Test
    fun send_unknownTransactionType_fails() {
        val error = broadcastFails("unknown transaction type")
        transactionMissing()

        send().assertError(error)
    }

    @Test
    fun send_nonceTooLowAndTxExists_returnsTransaction() {
        broadcastFails("nonce too low")
        transactionFound()

        send().assertValue(transaction)
    }

    @Test
    fun send_nonceTooLowAndTxMissing_fails() {
        val error = broadcastFails("nonce too low")
        transactionMissing()

        send().assertError(error)
    }

    @Test
    fun send_unlistedRpcErrorAndTxExists_returnsTransaction() {
        broadcastFails("internal error")
        transactionFound()

        send().assertValue(transaction)
    }

    @Test
    fun send_nothingPosted_failsWithOriginalErrorWithoutLookup() {
        val error = broadcastFails(IOException("offline"), attempts = 0)

        send().assertError(error)
        verifyLookups(0)
    }

    @Test
    fun send_refusedButLookupNeverAnswers_failsWithRefusalAfterOneLookup() {
        val error = broadcastFails("insufficient funds")
        lookupAnswers(Single.never())

        val observer = startSend()
        clock.advanceTimeBy(4_999, TimeUnit.MILLISECONDS)
        observer.assertNotTerminated()
        clock.advanceTimeBy(1, TimeUnit.MILLISECONDS)

        observer.assertError(error)
        verifyLookups(1)
    }

    @Test
    fun send_answerLostAndTxFoundOnThirdLookup_returnsTransaction() {
        broadcastFails(IOException("lost"))
        transactionMissing()

        val observer = startSend()
        clock.advanceTimeBy(1, TimeUnit.SECONDS)
        observer.assertNotTerminated()
        transactionFound()
        clock.advanceTimeBy(1, TimeUnit.SECONDS)

        observer.assertValue(transaction)
        verifyLookups(3)
    }

    @Test
    fun send_answerLostAndTxMissing_failsUnconfirmedAfterLookupWindow() {
        val error = broadcastFails(IOException("lost"))
        transactionMissing()

        val observer = startSend()
        clock.advanceTimeBy(14_999, TimeUnit.MILLISECONDS)
        observer.assertNotTerminated()
        clock.advanceTimeBy(1, TimeUnit.MILLISECONDS)

        observer.assertUnconfirmed(error)
    }

    @Test
    fun send_refusedAfterTwoAttemptsAndTxMissing_failsUnconfirmed() {
        val error = broadcastFails("nonce too low", attempts = 2)
        transactionMissing()

        val observer = startSend()
        clock.advanceTimeBy(LOOKUP_WINDOW, TimeUnit.SECONDS)

        observer.assertUnconfirmed(error)
    }

    @Test
    fun send_refusalTextInTransportError_failsUnconfirmed() {
        val error = broadcastFails(IOException("insufficient funds"))
        transactionMissing()

        val observer = startSend()
        clock.advanceTimeBy(LOOKUP_WINDOW, TimeUnit.SECONDS)

        observer.assertUnconfirmed(error)
    }

    @Test
    fun send_lookupBlocksItsThread_failsUnconfirmedInTime() {
        RxJavaPlugins.setIoSchedulerHandler(null)
        val release = CountDownLatch(1)
        val error = broadcastFails(IOException("lost"))
        lookupAnswers(Single.fromCallable {
            release.await()
            FOUND
        })

        val observer = startSend()
        clock.advanceTimeBy(LOOKUP_WINDOW, TimeUnit.SECONDS)
        release.countDown()

        observer.assertUnconfirmed(error)
    }

    @Test
    fun send_disposedDuringLookups_stopsLookingUp() {
        broadcastFails(IOException("lost"))
        transactionMissing()

        val observer = startSend()
        observer.dispose()
        clock.advanceTimeBy(LOOKUP_WINDOW, TimeUnit.SECONDS)

        observer.assertNotTerminated()
        verifyLookups(1)
    }

    @Test
    fun sendRawTransaction_offlineBroadcast_isNotTracked() {
        blockchain.sendRawTransaction(byteArrayOf(9))

        verify(exactly = 1) {
            syncer.single(withArg<SendRawTransactionJsonRpc> { assertNull(it.broadcastAttempts) })
        }
    }

    private fun send() = startSend().await()

    private fun startSend() = blockchain.send(mockk(), mockk()).test()

    private fun broadcastFails(message: String, attempts: Int = 1): Throwable =
        broadcastFails(JsonRpc.ResponseError.RpcError(RpcResponse.Error(-32000, message)), attempts)

    private fun broadcastFails(error: Throwable, attempts: Int = 1): Throwable {
        every { syncer.single(ofType<SendRawTransactionJsonRpc>()) } answers {
            repeat(attempts) { firstArg<SendRawTransactionJsonRpc>().broadcastAttempts?.onPosted() }
            Single.error(error)
        }
        return error
    }

    private fun lookupAnswers(answer: Single<RpcTransaction>) {
        every { syncer.single(ofType<GetTransactionByHashJsonRpc>()) } returns answer
    }

    private fun transactionFound() = lookupAnswers(Single.just(FOUND))

    private fun verifyLookups(count: Int) =
        verify(exactly = count) { syncer.single(ofType<GetTransactionByHashJsonRpc>()) }

    private fun TestObserver<Transaction>.assertUnconfirmed(cause: Throwable) {
        val error = errors().single() as BroadcastUnconfirmed
        assertArrayEquals(transaction.hash, error.transactionHash)
        assertSame(cause, error.cause)
    }

    private fun transactionMissing() {
        every { syncer.single(ofType<GetTransactionByHashJsonRpc>()) } returns Single.error(JsonRpc.ResponseError.InvalidResult(null))
        every { syncer.single(ofType<GetTransactionReceiptJsonRpc>()) } returns Single.error(JsonRpc.ResponseError.InvalidResult(null))
    }

    private class GatedApiStorage : IApiStorage {
        val saveGate = CompletableDeferred<Unit>()

        override suspend fun getLastBlockHeight(): Long? = null
        override suspend fun saveLastBlockHeight(lastBlockHeight: Long) = saveGate.await()
        override suspend fun getAccountState(): AccountState? = null
        override suspend fun saveAccountState(state: AccountState) = Unit
    }

    companion object {
        private const val HEIGHT = 1_000L
        private const val LOOKUP_WINDOW = 15L
        private val FOUND = mockk<RpcTransaction>()
    }
}
