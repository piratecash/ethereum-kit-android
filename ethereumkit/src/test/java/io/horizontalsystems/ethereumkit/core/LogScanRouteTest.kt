package io.horizontalsystems.ethereumkit.core

import co.touchlab.kermit.Logger
import io.horizontalsystems.ethereumkit.api.core.RpcResponse
import io.horizontalsystems.ethereumkit.api.jsonrpc.JsonRpc.ResponseError.RpcError
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.net.URI

class LogScanRouteTest {

    @Test
    fun isTemporary_overloadedOrLaggingNode_true() {
        val errors = listOf(
            IOException("timeout"),
            RuntimeException(IOException("timeout")),
            http(408), http(429), http(503),
            rpc(-32005, "limit exceeded"),
            rpc(-32603, "Internal error"),
            rpc(-32000, "filter not found"),
            rpc(-32000, "header not found"),
            rpc(-32029, "Too Many Requests"),
            rpc(-32000, "rate limit exceeded: more than 10 requests per second"),
        )

        assertEquals(emptyList<Throwable>(), errors.filterNot { it.isTemporary() })
    }

    @Test
    fun isTemporary_answerToThisVeryRequest_false() {
        val errors = listOf(
            http(403), http(413),
            rpc(-32005, "query returned more than 10000 results"),
            rpc(-32005, "block range limit exceeded"),
            rpc(-32602, "exceed maximum block range: 5000"),
            rpc(3, "execution reverted"),
            rpc(-32603, "execution reverted: rate limit exceeded"),
            rpc(-32601, "method not found"),
            IllegalArgumentException("bad log"),
        )

        assertEquals(emptyList<Throwable>(), errors.filter { it.isTemporary() })
    }

    @Test
    fun request_cancelledDuringCall_dropsLateAnswer() = runTest {
        lateinit var scan: Job
        var delivered = false
        scan = launch {
            LogScanRoute(listOf(URI("https://node")), Logger).request { _, _ -> scan.cancel() }
            delivered = true
        }

        scan.join()

        assertFalse(delivered)
    }

    @Test
    fun request_alreadyCancelled_asksNobody() = runTest {
        var asked = false
        launch {
            cancel()
            LogScanRoute(listOf(URI("https://node")), Logger).request { _, _ -> asked = true }
        }.join()

        assertFalse(asked)
    }

    private fun rpc(code: Int, message: String) = RpcError(RpcResponse.Error(code, message))
    private fun http(code: Int) = HttpException(Response.error<Any>(code, "".toResponseBody()))
}
