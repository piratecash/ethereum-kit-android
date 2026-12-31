package io.horizontalsystems.ethereumkit.core

import com.google.gson.Gson
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.network.EtherscanService
import okhttp3.HttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList

/** An Etherscan-like explorer over HTTP that honours block bounds, order and page size. */
internal class FakeExplorer(private val address: Address, private val pageSize: Int) {
    private val server = MockWebServer()

    val transactions = mutableListOf<Map<String, String>>()
    val internalTransfers = mutableListOf<Map<String, String>>()
    val tokenTransfers = mutableListOf<Map<String, String>>()
    val requests = CopyOnWriteArrayList<Request>()
    var failsOn: (Request) -> Boolean = { false }
    var honoursBounds = true

    data class Request(val action: String, val startBlock: Long, val endBlock: Long?, val sort: String)

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = respond(requireNotNull(request.requestUrl))
        }
        server.start()
    }

    fun provider(): EtherscanTransactionProvider =
        EtherscanTransactionProvider(EtherscanService(server.url("/").toString(), emptyList(), 1, listPageSize = pageSize), address)

    fun shutdown() = server.shutdown()

    private fun respond(url: HttpUrl): MockResponse {
        fun parameter(name: String) = url.queryParameter(name)

        val request = Request(
            action = parameter("action").orEmpty(),
            startBlock = parameter("startblock")?.toLong() ?: 0,
            endBlock = parameter("endblock")?.toLong(),
            sort = parameter("sort").orEmpty()
        )
        requests.add(request)
        if (failsOn(request)) return MockResponse().setResponseCode(500)

        val rows = when (request.action) {
            "txlist" -> transactions
            "txlistinternal" -> internalTransfers
            "tokentx" -> tokenTransfers
            else -> error("Unexpected action ${request.action}")
        }
            .filter { !honoursBounds || it.getValue("blockNumber").toLong() in request.startBlock..(request.endBlock ?: Long.MAX_VALUE) }
            .sortedBy { it.getValue("blockNumber").toLong() }
            .let { if (request.sort == "desc") it.reversed() else it }
            .take(requireNotNull(parameter("offset")).toInt())

        val status = if (rows.isEmpty()) "0" else "1"
        return MockResponse().setBody(Gson().toJson(mapOf("status" to status, "message" to "OK", "result" to rows)))
    }
}
