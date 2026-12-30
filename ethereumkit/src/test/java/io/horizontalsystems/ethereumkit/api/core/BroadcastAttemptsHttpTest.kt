package io.horizontalsystems.ethereumkit.api.core

import co.touchlab.kermit.Logger
import io.horizontalsystems.ethereumkit.api.jsonrpc.JsonRpc.ResponseError.RpcError
import io.horizontalsystems.ethereumkit.api.jsonrpc.SendRawTransactionJsonRpc
import io.horizontalsystems.ethereumkit.core.EthereumKit
import io.horizontalsystems.ethereumkit.core.EthereumKit.BroadcastUnconfirmed
import io.horizontalsystems.ethereumkit.core.TransactionBuilder
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.Transaction
import io.horizontalsystems.ethereumkit.network.BroadcastAttempts
import io.mockk.every
import io.mockk.mockk
import io.reactivex.plugins.RxJavaPlugins
import io.reactivex.schedulers.Schedulers
import io.reactivex.schedulers.TestScheduler
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import java.net.ConnectException
import java.net.URI
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BroadcastAttemptsHttpTest {
    private val server = MockWebServer()
    private val clock = TestScheduler()
    private val broadcastAnswers = ConcurrentLinkedQueue<MockResponse>()
    private val lookups = AtomicInteger(0)
    private var lookupAnswer = MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"result":null}""")

    private val transaction = Transaction(hash = byteArrayOf(1, 2, 3), timestamp = 0, isFailed = false)
    private val transactionBuilder = mockk<TransactionBuilder> {
        every { transaction(any(), any()) } returns this@BroadcastAttemptsHttpTest.transaction
        every { encode(any(), any()) } returns byteArrayOf(9)
    }

    @Before
    fun setUp() {
        Logger.setLogWriters(emptyList())
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        RxJavaPlugins.setComputationSchedulerHandler { clock }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if ("eth_sendRawTransaction" in request.body.readUtf8()) return checkNotNull(broadcastAnswers.poll())
                lookups.incrementAndGet()
                return lookupAnswer
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        RxJavaPlugins.reset()
        server.shutdown()
    }

    @Test
    fun send_connectionDroppedAfterRequest_failsUnconfirmed() {
        broadcastAnswers += DROPPED

        val error = send().errors().single() as BroadcastUnconfirmed

        assertArrayEquals(transaction.hash, error.transactionHash)
        assertTrue(broadcastAnswers.isEmpty())
    }

    @Test
    fun send_connectionDroppedButNodeHasTransaction_returnsTransaction() {
        broadcastAnswers += DROPPED
        lookupAnswer = MockResponse().setBody(
            requireNotNull(javaClass.classLoader?.getResource("rpc/eip7702_activation.json")).readText()
        )

        send().assertValue(transaction)
    }

    @Test
    fun send_refusedByOnlyEndpoint_failsWithRefusal() {
        broadcastAnswers += REFUSED

        send().assertError(RpcError::class.java)
    }

    @Test
    fun send_nodeErrorWithoutText_failsUnconfirmed() {
        broadcastAnswers += MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"error":{"code":-32000}}""")

        val error = send().errors().single() as BroadcastUnconfirmed

        assertEquals("", (error.cause as RpcError).error.message)
    }

    @Test
    fun send_firstEndpointDropsSecondRefuses_failsUnconfirmed() {
        broadcastAnswers += listOf(DROPPED, REFUSED)

        val error = send(endpoints = 2).errors().single() as BroadcastUnconfirmed

        assertTrue(error.cause is RpcError)
    }

    @Test
    fun send_repeatedByOkHttpThenRefused_failsUnconfirmed() {
        broadcastAnswers += listOf(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"), REFUSED)

        val error = send().errors().single() as BroadcastUnconfirmed

        assertTrue(error.cause is RpcError)
    }

    @Test
    fun send_rateLimited_failsWithOriginalErrorWithoutLookup() {
        broadcastAnswers += RATE_LIMITED

        val error = send().errors().single() as HttpException

        assertEquals(429, error.code())
        assertEquals(0, lookups.get())
    }

    @Test
    fun send_firstEndpointRateLimitedSecondRefuses_failsWithRefusal() {
        broadcastAnswers += listOf(RATE_LIMITED, REFUSED)

        send(endpoints = 2).assertError(RpcError::class.java)
    }

    @Test
    fun send_noConnection_failsWithOriginalErrorWithoutLookup() {
        val uri = uri(0)
        server.shutdown()

        val error = send(listOf(uri)).errors().single()

        assertTrue(error.cause is ConnectException)
        assertEquals(0, clock.now(TimeUnit.SECONDS))
    }

    @Test
    fun toJson_trackedBroadcast_sameBodyAsUntracked() {
        val raw = byteArrayOf(9)

        assertEquals(
            EthereumKit.gson.toJson(SendRawTransactionJsonRpc(raw)),
            EthereumKit.gson.toJson(SendRawTransactionJsonRpc(raw, BroadcastAttempts())),
        )
    }

    private fun send(endpoints: Int = 1) = send(List(endpoints, ::uri))

    private fun send(uris: List<URI>) = blockchain(uris).send(mockk(), mockk()).test().also { observer ->
        if (!observer.isTerminated) clock.advanceTimeBy(15, TimeUnit.SECONDS)
    }

    private fun blockchain(uris: List<URI>) = RpcBlockchain(
        address = Address("0x0000000000000000000000000000000000000001"),
        storage = mockk(relaxed = true),
        syncer = ApiRpcSyncer(
            NodeApiProvider(uris, EthereumKit.gson, logger = Logger.withTag("Test")), mockk(relaxed = true), syncInterval = 15
        ),
        transactionBuilder = transactionBuilder,
        logger = Logger.withTag("Test"),
    )

    // An address, not a name: "localhost" may resolve to two, and OkHttp would then try both.
    private fun uri(index: Int) = URI("http://127.0.0.1:${server.port}/$index")

    companion object {
        private val DROPPED = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        private val RATE_LIMITED = MockResponse().setResponseCode(429)
        private val REFUSED =
            MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"nonce too low"}}""")
    }
}
