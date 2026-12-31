package io.horizontalsystems.ethereumkit.network

import okhttp3.Interceptor
import okhttp3.Response
import java.util.concurrent.atomic.AtomicInteger

/**
 * One broadcast call may POST several times: OkHttp's own resends, the walk over RPC endpoints.
 * Counts the POSTs after which a node may hold the transaction. Public only for the kit's modules.
 */
class BroadcastAttempts {
    private val posted = AtomicInteger(0)

    internal val count: Int
        get() = posted.get()

    internal fun onPosted() {
        posted.incrementAndGet()
    }

    private fun onNotTaken() {
        posted.decrementAndGet()
    }

    /** A network interceptor sees every physical POST, OkHttp's own resends included, once a connection is up. */
    internal object Counter : Interceptor {
        private const val HTTP_TOO_MANY_REQUESTS = 429

        override fun intercept(chain: Interceptor.Chain): Response {
            val attempts = chain.request().tag(BroadcastAttempts::class.java)
            attempts?.onPosted()
            val response = chain.proceed(chain.request())
            if (response.code == HTTP_TOO_MANY_REQUESTS) attempts?.onNotTaken()
            return response
        }
    }
}
