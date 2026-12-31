package io.horizontalsystems.ethereumkit.api.jsonrpc

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.annotations.SerializedName
import io.horizontalsystems.ethereumkit.api.core.RpcResponse
import io.horizontalsystems.ethereumkit.network.BroadcastAttempts
import java.lang.reflect.Type

abstract class JsonRpc<T>(
        val method: String,
        val params: List<Any>,
        /** Set only for a send that has to learn whether the transaction left the device. */
        @Transient val broadcastAttempts: BroadcastAttempts? = null
) {
    @SerializedName("jsonrpc")
    val version: String = "2.0"
    var id: Int = 1

    protected abstract val typeOfResult: Type

    fun parseResponse(response: RpcResponse, gson: Gson): T {
        response.error?.let { error ->
            // Gson ignores the non-null type: a node may send an error without a text.
            val message: String? = error.message
            throw ResponseError.RpcError(error.copy(message = message.orEmpty()))
        }

        val result = parseResult(response.result, gson)
        if (result == null) {
            throw ResponseError.InvalidResult(result.toString())
        }

        return result
    }

    private fun parseResult(result: JsonElement?, gson: Gson): T = try {
        gson.fromJson(result, typeOfResult)
    } catch (error: Throwable) {
        throw ResponseError.InvalidResult(result.toString())
    }

    sealed class ResponseError : Throwable() {
        class RpcError(val error: RpcResponse.Error) : ResponseError()
        class InvalidResult(val result: Any?) : ResponseError()
    }
}
