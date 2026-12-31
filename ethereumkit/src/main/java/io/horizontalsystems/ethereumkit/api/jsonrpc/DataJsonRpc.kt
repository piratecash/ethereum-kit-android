package io.horizontalsystems.ethereumkit.api.jsonrpc

import io.horizontalsystems.ethereumkit.network.BroadcastAttempts

open class DataJsonRpc(
        method: String,
        params: List<Any>,
        broadcastAttempts: BroadcastAttempts? = null
) : JsonRpc<ByteArray>(method, params, broadcastAttempts) {
    @Transient
    override val typeOfResult = ByteArray::class.java
}
