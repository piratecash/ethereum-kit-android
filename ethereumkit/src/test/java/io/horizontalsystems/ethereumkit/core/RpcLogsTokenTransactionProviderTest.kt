package io.horizontalsystems.ethereumkit.core

import co.touchlab.kermit.Logger as KermitLogger
import io.horizontalsystems.ethereumkit.api.jsonrpc.JsonRpc
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.ProviderTokenTransaction
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import okhttp3.Credentials
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

class RpcLogsTokenTransactionProviderTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        // The module's unit tests have no Android stubs, so a real log writer would hit android.util.Log.
        KermitLogger.setLogWriters(emptyList())
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun getTokenTransactions_sourceWithBasicAuth_sendsAuthorizationHeader() = runTest {
        val request = firstRequestOf(auth = "node-secret")

        assertEquals(Credentials.basic("", "node-secret"), request)
    }

    @Test
    fun getTokenTransactions_sourceWithoutAuth_sendsNoAuthorizationHeader() = runTest {
        assertNull(firstRequestOf(auth = null))
    }

    @Test
    fun getTokenTransactions_decimalsCallFails_returnsUnresolvedMetaAndCachesIt() {
        val node = TransferNode(failDecimals = true)
        val provider = provider(node)

        val failed = scanSingleTransfer(provider)
        node.failDecimals = false
        val cached = scanSingleTransfer(provider)

        assertFalse(failed.tokenMetaResolved)
        assertEquals(18, failed.tokenDecimal)
        assertFalse(cached.tokenMetaResolved)
        assertEquals(1, node.decimalsCalls.get())
    }

    @Test
    fun getTokenTransactions_decimalsCallSucceeds_returnsResolvedMetaAndCachesIt() {
        val node = TransferNode(failDecimals = false)
        val provider = provider(node)

        val first = scanSingleTransfer(provider)
        scanSingleTransfer(provider)

        assertTrue(first.tokenMetaResolved)
        assertEquals(6, first.tokenDecimal)
        assertEquals(1, node.decimalsCalls.get())
    }

    @Test
    fun scanTokenTransactions_wideWindowRefused_narrowsAndKeepsWidth() = runTest {
        val nodes = ScanNodes()
        nodes.failure = { call -> rpcError(-32602, "exceed maximum block range").takeIf { call.isWindowWiderThan(5_000) } }

        val portions = provider(nodes).scanTokenTransactions(1, 15_000).toList()

        assertEquals(listOf(4_999L, 9_998L, 14_997L, 15_000L), portions.map { it.lastScannedBlock })
        assertEquals("three refusals, then only served windows", 3 + 4, nodes.windows.size)
    }

    @Test
    fun scanTokenTransactions_nodeTooSlowForWideWindow_narrows() = runTest {
        listOf(408, 504).forEach { code ->
            val nodes = ScanNodes()
            nodes.failure = { call -> MockResponse().setResponseCode(code).takeIf { call.isWindowWiderThan(10_000) } }

            val portions = provider(nodes).scanTokenTransactions(1, 15_000).toList()

            assertEquals(listOf(9_998L, 15_000L), portions.map { it.lastScannedBlock })
        }
    }

    @Test
    fun scanTokenTransactions_cancelledWhileLogsArrive_looksNothingUp() = runTest {
        lateinit var scan: Job
        val nodes = ScanNodes(transferBlocks = listOf(50, 60))
        val askedAfterCancel = mutableListOf<String>()
        nodes.failure = { call ->
            if (scan.isCancelled && "Filter" !in call.body) askedAfterCancel += call.body
            if ("eth_getFilterLogs" in call.body) scan.cancel()
            null
        }
        val provider = provider(nodes)
        scan = launch { provider.scanTokenTransactions(1, 100).collect {} }

        scan.join()

        assertEquals(emptyList<String>(), askedAfterCancel)
    }

    @Test
    fun scanTokenTransactions_limitExceeded_repeatsWindowOnNextNodeAndReturnsToFirst() = runTest {
        val nodes = ScanNodes()
        nodes.failure = { call -> rpcError(-32005, "limit exceeded").takeIf { call.isWindow && nodes.windows.size in setOf(1, 3) } }

        provider(nodes, count = 2).scanTokenTransactions(1, 60_000).toList()

        assertEquals(
            listOf(0 to 1L..39_992L, 1 to 1L..39_992L, 1 to 39_993L..60_000L, 0 to 39_993L..60_000L),
            nodes.windows
        )
        assertEquals("A success starts the pauses over", 100L + 100L, currentTime)
    }

    @Test
    fun scanTokenTransactions_onlyLastOfManyNodesWorks_reachesIt() = runTest {
        val nodes = ScanNodes()
        nodes.failure = { call -> MockResponse().setResponseCode(503).takeIf { call.node < 12 } }

        val portions = provider(nodes, count = 13).scanTokenTransactions(1, 100).toList()

        assertEquals(listOf(100L), portions.map { it.lastScannedBlock })
        assertEquals("Pauses grow by 100 ms up to a second", (1..10).sumOf { it * 100L } + 2 * 1_000L, currentTime)
    }

    @Test
    fun scanTokenTransactions_nodesStopAnswering_keepsEarlierPortionsAndFails() = runTest {
        val nodes = ScanNodes()
        nodes.failure = { call -> MockResponse().setResponseCode(429).takeIf { call.isWindow && nodes.windows.size > 1 } }
        val portions = mutableListOf<Long>()

        val error = errorOf { provider(nodes, count = 2).scanTokenTransactions(1, 60_000).collect { portions += it.lastScannedBlock } }

        assertEquals(listOf(39_992L), portions)
        assertTrue(error is HttpException)
    }

    @Test
    fun scanTokenTransactions_everyNodeRefusesNarrowestWindow_notServed() = runTest {
        val nodes = ScanNodes()
        nodes.failure = { call -> rpcError(-32602, "exceed maximum block range: 25").takeIf { call.isWindow } }

        val error = errorOf { provider(nodes, count = 2).scanTokenTransactions(1, 60_000).toList() }

        assertTrue(error is LogScanNotServedException)
    }

    @Test
    fun scanTokenTransactions_everyNodeReturnsNull_isNotTakenForRefusal() = runTest {
        val nodes = ScanNodes()
        nodes.failure = { call -> rpcResult("null").takeIf { call.isWindow } }

        val error = errorOf { provider(nodes, count = 2).scanTokenTransactions(1, 60_000).toList() }

        assertTrue(error is JsonRpc.ResponseError.InvalidResult)
    }

    // The nodes have proved that they can scan, so the rest of the range is unfinished, not unavailable.
    @Test
    fun scanTokenTransactions_refusedAfterDeliveredPortion_failsWithNodeError() = runTest {
        val nodes = ScanNodes()
        nodes.failure = { call -> rpcError(-32602, "exceed maximum block range").takeIf { call.isWindow && nodes.windows.size > 1 } }

        val error = errorOf { provider(nodes, count = 2).scanTokenTransactions(1, 60_000).toList() }

        assertTrue(error is JsonRpc.ResponseError.RpcError)
    }

    @Test
    fun scanTokenTransactions_singleRefusalOfNarrowestWindow_isRetried() = runTest {
        val nodes = ScanNodes()
        nodes.failure = { call ->
            rpcError(-32602, "exceed maximum block range")
                .takeIf { call.isWindowWiderThan(5_000) || call.isWindow && nodes.windows.size == 5 }
        }

        val portions = provider(nodes, count = 2).scanTokenTransactions(1, 15_000).toList()

        assertEquals(15_000L, portions.last().lastScannedBlock)
    }

    @Test
    fun scanTokenTransactions_nodesFailDuringLookup_repeatsPortionAndKeepsTransferComplete() = runTest {
        val lookups = listOf("eth_getBlockByNumber", DECIMALS_SELECTOR, "eth_getTransactionReceipt")
        lookups.flatMap { listOf(it to 503, it to 403) }.forEach { (lookup, httpCode) ->
            val nodes = ScanNodes(transferBlocks = listOf(50))
            val failures = mutableListOf(MockResponse().setResponseCode(httpCode), rpcError(-32603, "Internal error"))
            nodes.failure = { call -> if (lookup in call.body) failures.removeFirstOrNull() else null }

            val transfer = provider(nodes, count = 2).scanTokenTransactions(1, 100).toList().single().transactions.single()

            assertEquals(lookup, 2, nodes.windows.size)
            assertEquals(lookup, 100L, transfer.timestamp)
            assertEquals(lookup, 6, transfer.tokenDecimal)
            assertTrue(lookup, transfer.tokenMetaResolved)
            assertEquals(lookup, 21_000L, transfer.gasUsed)
        }
    }

    // Otherwise one spam token plus one dead node would stop the scan at this block forever.
    @Test
    fun scanTokenTransactions_oneNodeRevertsAnotherFails_usesFallbackWithoutRetry() = runTest {
        val nodes = ScanNodes(transferBlocks = listOf(50))
        nodes.failure = { call ->
            when {
                DECIMALS_SELECTOR !in call.body -> null
                call.node == 0 -> rpcError(3, "execution reverted")
                else -> MockResponse().setResponseCode(503)
            }
        }

        val transfer = provider(nodes, count = 2).scanTokenTransactions(1, 100).toList().single().transactions.single()

        assertFalse(transfer.tokenMetaResolved)
        assertEquals(1, nodes.windows.size)
    }

    @Test
    fun scanTokenTransactions_receiptMethodNotFound_usesFallbackWithoutRetry() = runTest {
        val nodes = ScanNodes(transferBlocks = listOf(50))
        nodes.failure = { call -> rpcError(-32601, "method not found").takeIf { "eth_getTransactionReceipt" in call.body } }

        val transfer = provider(nodes).scanTokenTransactions(1, 100).toList().single().transactions.single()

        assertEquals(0L, transfer.gasUsed)
        assertEquals(1, nodes.windows.size)
    }

    @Test
    fun scanTokenTransactions_malformedLog_skipsOnlyIt() = runTest {
        val nodes = ScanNodes(transferBlocks = listOf(50, 60), malformedBlock = 50)

        val transfers = provider(nodes).scanTokenTransactions(1, 100).toList().single().transactions

        assertEquals(listOf(60L), transfers.map { it.blockNumber })
    }

    @Test
    fun fetchBlockNumber_limitExceeded_isRetried() = runTest {
        val nodes = ScanNodes()
        var failuresLeft = 3
        nodes.failure = { rpcError(-32005, "limit exceeded").takeIf { failuresLeft-- > 0 } }

        assertEquals(1_000L, provider(nodes).fetchBlockNumber())
    }

    private suspend fun errorOf(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (e: Throwable) {
        e
    }

    private fun provider(nodes: Dispatcher, count: Int = 1, auth: String? = null): RpcLogsTokenTransactionProvider {
        server.dispatcher = nodes
        return RpcLogsTokenTransactionProvider(
            uris = List(count) { URI(server.url("/$it").toString()) },
            address = ADDRESS,
            chainId = 1,
            auth = auth
        )
    }

    private class Call(val node: Int, val body: String, val incomingWindow: LongRange?) {
        val isWindow get() = incomingWindow != null
        fun isWindowWiderThan(blocks: Long) = incomingWindow != null && incomingWindow.last - incomingWindow.first >= blocks
    }

    /** Several nodes behind one server, told apart by the path; [failure] may replace the answer to any call. */
    private class ScanNodes(
        private val transferBlocks: List<Long> = emptyList(),
        private val malformedBlock: Long? = null
    ) : Dispatcher() {
        /** Every asked window of incoming transfers with the node it was asked from. */
        val windows = mutableListOf<Pair<Int, LongRange>>()
        var failure: (Call) -> MockResponse? = { null }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val body = request.body.readUtf8()
            val method = METHOD_REGEX.find(body)?.groupValues?.get(1)
            val window = body.takeIf { method == "eth_newFilter" && INCOMING_TOPICS in it }?.let(::range)
            val call = Call(requireNotNull(request.path).trim('/').toInt(), body, window)
            window?.let { windows += call.node to it }
            return failure(call) ?: when (method) {
                "eth_blockNumber" -> rpcResult("\"0x3e8\"")
                "eth_newFilter" -> rpcResult(if (window != null) "\"0x1\"" else "\"0x2\"")
                "eth_getFilterLogs" -> rpcResult(if ("\"0x1\"" in body) transferBlocks.joinToString(",", "[", "]", transform = ::log) else "[]")
                "eth_getBlockByNumber" -> rpcResult("""{"number":"0x32","timestamp":"0x64"}""")
                "eth_getTransactionReceipt" -> rpcResult("""{"gasUsed":"0x5208","cumulativeGasUsed":"0x5208"}""")
                "eth_call" -> rpcResult(if (DECIMALS_SELECTOR in body) "\"0x${"6".padStart(64, '0')}\"" else "\"0x\"")
                else -> rpcResult("null")
            }
        }

        private fun range(body: String): LongRange {
            val (from, to) = listOf("fromBlock", "toBlock").map {
                requireNotNull(Regex("\"$it\":\"0x([0-9a-f]+)\"").find(body)).groupValues[1].toLong(16)
            }
            return from..to
        }

        private fun log(block: Long): String {
            val log = TRANSFER_LOG.replace("0x3e0", "0x${block.toString(16)}").replace("ab".repeat(32), block.toString().padStart(64, '0'))
            return if (block == malformedBlock) log.replace("22".repeat(32), "zz") else log
        }
    }

    private fun scanSingleTransfer(provider: RpcLogsTokenTransactionProvider): ProviderTokenTransaction =
        runBlocking { provider.getTokenTransactions(-100L) }.transactions.single()

    /** Answers one incoming Transfer log; the decimals() call fails while [failDecimals] is set. */
    private class TransferNode(@Volatile var failDecimals: Boolean) : Dispatcher() {
        val decimalsCalls = AtomicInteger()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val body = request.body.readUtf8()
            val method = METHOD_REGEX.find(body)?.groupValues?.get(1)
            return when (method) {
                "eth_blockNumber" -> rpcResult("\"0x3e8\"")
                "eth_newFilter" -> rpcResult("\"0x1\"")
                "eth_getFilterLogs" -> rpcResult("[$TRANSFER_LOG]")
                "eth_getBlockByNumber" -> rpcResult("""{"number":"0x3e0","timestamp":"0x64"}""")
                "eth_call" -> if (body.contains(DECIMALS_SELECTOR)) decimals() else rpcResult("\"0x\"")
                else -> rpcResult("null")
            }
        }

        private fun decimals(): MockResponse {
            decimalsCalls.incrementAndGet()
            return if (failDecimals) {
                rpcError(-32000, "execution reverted")
            } else {
                rpcResult("\"0x${"6".padStart(64, '0')}\"")
            }
        }
    }

    private suspend fun firstRequestOf(auth: String?): String? {
        provider(ScanNodes(), auth = auth).fetchBlockNumber()

        return server.takeRequest().getHeader("Authorization")
    }

    companion object {
        private val ADDRESS = Address("0x0000000000000000000000000000000000000001")
        private val METHOD_REGEX = Regex("\"method\":\"([a-zA-Z_]+)\"")
        private const val DECIMALS_SELECTOR = "313ce567"
        private const val INCOMING_TOPICS = "3b3ef\",null,"

        private fun rpcResult(json: String) = MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"result":$json}""")
        private fun rpcError(code: Int, message: String) =
            MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"error":{"code":$code,"message":"$message"}}""")

        private val TRANSFER_LOG = """
            {"transactionHash":"0x${"ab".repeat(32)}","transactionIndex":"0x0","logIndex":"0x0",
            "address":"0x${"33".repeat(20)}","blockHash":"0x${"cd".repeat(32)}","blockNumber":"0x3e0",
            "data":"0x${"1".padStart(64, '0')}","removed":false,
            "topics":["0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef",
            "0x${"22".repeat(32)}","0x${"1".padStart(64, '0')}"]}
        """.trimIndent()
    }
}
