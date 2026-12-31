package io.horizontalsystems.ethereumkit.core

import io.horizontalsystems.ethereumkit.api.jsonrpc.JsonRpc
import io.horizontalsystems.ethereumkit.network.BroadcastAttempts
import io.reactivex.Single
import io.reactivex.schedulers.Schedulers
import java.util.Locale
import java.util.concurrent.TimeUnit

// Whole phrases only: the refusal "unknown transaction type" contains "known transaction".
private val knownTransactionMessage =
    Regex("(?<![a-z])(already known|alreadyknown|already imported|known transaction)(?![a-z])")

private val permanentErrorMessages = listOf(
    "invalid sender",
    "nonce too low",
    "transaction underpriced",
    "replacement transaction underpriced",
    "insufficient funds",
    "intrinsic gas too low",
    "exceeds block gas limit",
    "chain id",
    "unknown transaction type",
    "transaction type not supported",
)

private const val LOOKUP_ANSWER_SECONDS = 5L
private const val LOOKUP_PERIOD_SECONDS = 1L
private const val LOOKUP_WINDOW_SECONDS = 15L

internal fun Throwable.isKnownTransactionError(): Boolean =
    knownTransactionMessage.containsMatchIn(rpcMessage())

internal fun Throwable.isPermanentBroadcastError(): Boolean {
    val message = rpcMessage()
    return permanentErrorMessages.any { message.contains(it) }
}

/**
 * A failed broadcast may still have delivered the transaction, and calling that a failure invites a second payment.
 * The error is passed on only when no node can hold the transaction; otherwise [exists] looks for it, and
 * [EthereumKit.BroadcastUnconfirmed] tells that it was not found. Public only for the kit's modules.
 */
fun Single<ByteArray>.confirmDelivery(
    hash: ByteArray,
    attempts: BroadcastAttempts,
    exists: () -> Single<Boolean>,
): Single<ByteArray> = onErrorResumeNext { error: Throwable ->
    val refused = error is JsonRpc.ResponseError.RpcError && error.isPermanentBroadcastError()
    when {
        error.isKnownTransactionError() -> Single.just(hash)
        attempts.count == 0 -> Single.error(error)
        attempts.count == 1 && refused -> lookUp(exists).hashOrError(hash, error)
        else -> lookUpUntilFound(exists).hashOrError(hash, EthereumKit.BroadcastUnconfirmed(hash, error))
    }
}

private fun Single<Boolean>.hashOrError(hash: ByteArray, error: Throwable): Single<ByteArray> =
    flatMap { found -> if (found) Single.just(hash) else Single.error(error) }

private fun lookUpUntilFound(exists: () -> Single<Boolean>): Single<Boolean> =
    lookUp(exists)
        .repeatWhen { completed -> completed.delay(LOOKUP_PERIOD_SECONDS, TimeUnit.SECONDS) }
        .filter { found -> found }
        .first(false)
        .timeout(LOOKUP_WINDOW_SECONDS, TimeUnit.SECONDS, Single.just(false))

/** On a thread of its own: a lookup may block, and the wait has to end regardless. */
private fun lookUp(exists: () -> Single<Boolean>): Single<Boolean> =
    Single.defer { Single.defer(exists).subscribeOn(Schedulers.io()).awaitAtMost(LOOKUP_ANSWER_SECONDS) }
        .onErrorReturnItem(false)

/** Unlike a plain [Single.timeout], leaves the source running, so its late error is not reported as undeliverable. */
internal fun <T : Any> Single<T>.awaitAtMost(seconds: Long): Single<T> = cache().timeout(seconds, TimeUnit.SECONDS)

internal fun IBlockchain.transactionExists(hash: ByteArray, timeoutMs: Long): Single<Boolean> {
    return getTransaction(hash)
        .timeout(timeoutMs, TimeUnit.MILLISECONDS)
        .map { true }
        .onErrorResumeNext {
            getTransactionReceipt(hash)
                .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                .map { true }
                .onErrorReturnItem(false)
        }
}

private fun Throwable.rpcMessage(): String {
    return when (this) {
        is JsonRpc.ResponseError.RpcError -> error.message
        else -> message.orEmpty()
    }.lowercase(Locale.US)
}
