package io.horizontalsystems.ethereumkit.core

import co.touchlab.kermit.Logger
import io.horizontalsystems.ethereumkit.api.core.RpcResponse
import io.horizontalsystems.ethereumkit.api.jsonrpc.JsonRpc.ResponseError.RpcError
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import retrofit2.HttpException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI

/** Every node explicitly refused even the narrowest window from the very start: this source cannot scan logs. */
class LogScanNotServedException(cause: Throwable) : Exception(cause)

/** Decides which node is asked next and for how many blocks. Lives as long as one scan. */
internal class LogScanRoute(private val uris: List<URI>, private val logger: Logger) {

    private val maxAttempts = maxOf(uris.size, MIN_ATTEMPTS)
    private var node = 0
    private var width = MAX_WIDTH
    private var failedAttempts = 0
    private var onlyRefusals = true

    /** Repeats [block] around the nodes until one of them answers or the attempts run out. */
    suspend fun <T> request(block: suspend (uri: URI, width: Long) -> T): T {
        while (true) {
            currentCoroutineContext().ensureActive()
            val answer = runCatching { block(uris[node], width) }
            // The call blocks through a cancellation; its late answer must not touch the run that replaced this one.
            currentCoroutineContext().ensureActive()
            answer.onSuccess { return it.also { onSuccess() } }.onFailure { onFailure(it) }
        }
    }

    private fun onSuccess() {
        failedAttempts = 0
        onlyRefusals = false
    }

    private suspend fun onFailure(error: Throwable) {
        val temporary = error.isTemporary()
        if (!temporary && width > MIN_WIDTH) {
            width /= 2
            logger.w { "Log scan: ${uris[node].host} refused (${error.reason()}), narrowing to $width blocks" }
            return
        }

        // An unreadable answer refuses nothing.
        if (temporary || error !is RpcError && error !is HttpException) onlyRefusals = false
        // A node that needs too long may still cope with a smaller window.
        if (error.isTimeout()) width = maxOf(width / 2, MIN_WIDTH)
        failedAttempts++
        logger.w { "Log scan: ${uris[node].host} failed (${error.reason()}), attempt $failedAttempts of $maxAttempts" }
        if (failedAttempts >= maxAttempts) throw if (onlyRefusals) LogScanNotServedException(error) else error

        node = (node + 1) % uris.size
        delay(minOf(failedAttempts * PAUSE_STEP_MILLIS, MAX_PAUSE_MILLIS))
    }

    private fun Throwable.reason(): String = if (this is RpcError) "code ${error.code}" else javaClass.simpleName

    private companion object {
        const val MIN_WIDTH = 4_999L
        const val MAX_WIDTH = MIN_WIDTH * 8
        const val MIN_ATTEMPTS = 10
        const val PAUSE_STEP_MILLIS = 100L
        const val MAX_PAUSE_MILLIS = 1_000L
    }
}

/** The same request may succeed later or on another node; any other failure is the node's answer to it. */
internal fun Throwable.isTemporary(): Boolean = when (this) {
    is IOException -> true
    is HttpException -> code() == 408 || code() == 429 || code() >= 500
    is RpcError -> error.isTemporary()
    // RxJava's blockingGet() wraps checked exceptions.
    else -> cause is IOException
}

private fun Throwable.isTimeout(): Boolean =
    this is InterruptedIOException || cause is InterruptedIOException || this is HttpException && (code() == 408 || code() == 504)

private fun RpcResponse.Error.isTemporary(): Boolean {
    val text = message.trim().lowercase()
    return when {
        text in LAGGING_NODE_ERRORS -> true
        // The words of a revert belong to the contract, whatever they say.
        "revert" in text -> false
        RATE_LIMIT.containsMatchIn(text) -> true
        // Checked before the code: nodes report both a rate limit and too many results as -32005.
        EXPLICIT_ANSWER.containsMatchIn(text) -> false
        else -> code in TEMPORARY_CODES || "limit exceeded" in text
    }
}

// A balanced endpoint answered from a machine that does not know the filter or the block yet.
private val LAGGING_NODE_ERRORS = setOf("filter not found", "header not found")
private val EXPLICIT_ANSWER = Regex("range|results|more than|not found")
private val RATE_LIMIT = Regex("rate.?limit|too many requests|per second")
private val TEMPORARY_CODES = setOf(-32005, -32603)
