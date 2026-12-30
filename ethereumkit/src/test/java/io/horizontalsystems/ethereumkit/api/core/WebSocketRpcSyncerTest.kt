package io.horizontalsystems.ethereumkit.api.core

import co.touchlab.kermit.Logger
import io.horizontalsystems.ethereumkit.api.jsonrpc.BlockNumberJsonRpc
import io.horizontalsystems.ethereumkit.api.jsonrpc.JsonRpc
import io.horizontalsystems.ethereumkit.api.jsonrpc.SendRawTransactionJsonRpc
import io.horizontalsystems.ethereumkit.core.EthereumKit
import io.horizontalsystems.ethereumkit.core.EthereumKit.BroadcastUnconfirmed
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.Transaction
import io.horizontalsystems.ethereumkit.network.BroadcastAttempts
import io.mockk.every
import io.mockk.mockk
import io.reactivex.plugins.RxJavaPlugins
import io.reactivex.schedulers.Schedulers
import io.reactivex.schedulers.TestScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class WebSocketRpcSyncerTest {
    private val clock = TestScheduler()
    private val socket = FakeWebSocket()
    private val syncer = WebSocketRpcSyncer(socket, EthereumKit.gson, Logger.withTag("Test"))
    private val attempts = BroadcastAttempts()

    @Before
    fun setUp() {
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        RxJavaPlugins.setComputationSchedulerHandler { clock }
    }

    @After
    fun tearDown() {
        RxJavaPlugins.reset()
    }

    @Test
    fun single_broadcastNeverAnswered_timesOutAfter30SecondsAsOneAttempt() {
        val observer = broadcast()
        clock.advanceTimeBy(29_999, TimeUnit.MILLISECONDS)
        observer.assertNotTerminated()
        clock.advanceTimeBy(1, TimeUnit.MILLISECONDS)

        observer.assertError(TimeoutException::class.java)
        assertEquals(1, attempts.count)
    }

    @Test
    fun single_broadcastNotWritten_countsNoAttempt() {
        socket.sendError = NodeWebSocket.SocketError.NotConnected

        broadcast().assertError(NodeWebSocket.SocketError.NotConnected)
        assertEquals(0, attempts.count)
    }

    @Test
    fun single_otherRequestNeverAnswered_keepsWaiting() {
        val observer = syncer.single(BlockNumberJsonRpc()).test()

        clock.advanceTimeBy(1, TimeUnit.HOURS)

        observer.assertNotTerminated()
    }

    @Test
    fun didUpdate_disconnectedAfterBroadcastTimedOut_raisesNoUndeliverableError() {
        val undeliverable = mutableListOf<Throwable>()
        RxJavaPlugins.setErrorHandler { undeliverable += it }
        broadcast()
        clock.advanceTimeBy(30, TimeUnit.SECONDS)

        syncer.didUpdate(WebSocketState.Disconnected(IOException("lost")))

        assertEquals(emptyList<Throwable>(), undeliverable)
    }

    @Test
    fun send_neitherBroadcastNorLookupsAnswered_failsUnconfirmedInTime() {
        val blockchain = RpcBlockchain(
            address = Address("0x0000000000000000000000000000000000000001"),
            storage = mockk(relaxed = true),
            syncer = syncer,
            transactionBuilder = mockk {
                every { transaction(any(), any()) } returns Transaction(byteArrayOf(1), timestamp = 0, isFailed = false)
                every { encode(any(), any()) } returns byteArrayOf(9)
            },
            logger = Logger.withTag("Test"),
        )

        val observer = blockchain.send(mockk(), mockk()).test()
        clock.advanceTimeBy(45, TimeUnit.SECONDS)

        observer.assertError(BroadcastUnconfirmed::class.java)
        assertEquals(1, socket.sent.count { it is SendRawTransactionJsonRpc })
    }

    private fun broadcast() = syncer.single(SendRawTransactionJsonRpc(byteArrayOf(9), attempts)).test()

    private class FakeWebSocket : IRpcWebSocket {
        val sent = mutableListOf<JsonRpc<*>>()
        var sendError: Throwable? = null

        override var listener: IRpcWebSocketListener? = null
        override val source = "fake"

        override fun start() = Unit
        override fun stop() = Unit
        override fun <T> send(rpc: JsonRpc<T>) {
            sendError?.let { throw it }
            sent += rpc
        }
    }
}
