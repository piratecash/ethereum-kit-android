package io.horizontalsystems.ethereumkit.api.core

import co.touchlab.kermit.Logger
import com.google.gson.Gson
import io.horizontalsystems.ethereumkit.api.jsonrpc.JsonRpc
import io.horizontalsystems.ethereumkit.network.BroadcastAttempts
import io.horizontalsystems.ethereumkit.network.JsonRpcService
import io.horizontalsystems.ethereumkit.network.RedactedLoggingInterceptor
import io.horizontalsystems.ethereumkit.network.SharedHttpClient
import io.reactivex.Single
import okhttp3.Credentials
import okhttp3.EventListener
import okhttp3.Interceptor
import retrofit2.Retrofit
import retrofit2.adapter.rxjava2.RxJava2CallAdapterFactory
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.converter.scalars.ScalarsConverterFactory
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

class NodeApiProvider(
    private val uris: List<URI>,
    private val gson: Gson,
    auth: String? = null,
    eventListenerFactory: EventListener.Factory? = null,
    logger: Logger
) : IRpcApiProvider {

    private val service: JsonRpcService
    private var currentRpcId = AtomicInteger(0)

    init {
        val loggingInterceptor = RedactedLoggingInterceptor(logger)

        val headersInterceptor = Interceptor { chain ->
            val requestBuilder = chain.request().newBuilder()
            auth?.let {
                requestBuilder.header("Authorization", Credentials.basic("", auth))
            }
            chain.proceed(requestBuilder.build())
        }

        val httpClient = SharedHttpClient.newClient {
            eventListenerFactory?.let { eventListenerFactory(it) }
            addInterceptor(loggingInterceptor)
            addInterceptor(headersInterceptor)
            addNetworkInterceptor(BroadcastAttempts.Counter)
        }

        val retrofit = Retrofit.Builder()
                .baseUrl("${uris.first()}/")
                .addCallAdapterFactory(RxJava2CallAdapterFactory.create())
                .addConverterFactory(ScalarsConverterFactory.create())
                .addConverterFactory(GsonConverterFactory.create(gson))
                .client(httpClient)
                .build()

        service = retrofit.create(JsonRpcService::class.java)
    }

    override val source: String = uris.first().host

    override fun <T: Any> single(rpc: JsonRpc<T>): Single<T> {
        rpc.id = currentRpcId.addAndGet(1)

        return Single.create { emitter ->
            var error: Throwable = ApiProviderError.ApiUrlNotFound

            for (uri in uris) {
                try {
                    val rpcResponse = service.call(uri, gson.toJson(rpc), rpc.broadcastAttempts).blockingGet()
                    val response = rpc.parseResponse(rpcResponse, gson)

                    emitter.onSuccess(response)
                    return@create
                } catch (throwable: Throwable) {
                    error = throwable
                    if (throwable is JsonRpc.ResponseError.RpcError) {
                        break
                    }
                }
            }
            emitter.onError(error)
        }
    }

    sealed class ApiProviderError : Throwable() {
        object ApiUrlNotFound : ApiProviderError()
    }

}
