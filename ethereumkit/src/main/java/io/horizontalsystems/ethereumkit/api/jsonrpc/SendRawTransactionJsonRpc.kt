package io.horizontalsystems.ethereumkit.api.jsonrpc

import io.horizontalsystems.ethereumkit.network.BroadcastAttempts

class SendRawTransactionJsonRpc(
        @Transient val signedTransaction: ByteArray,
        broadcastAttempts: BroadcastAttempts? = null
) : DataJsonRpc(
        method = "eth_sendRawTransaction",
        params = listOf(signedTransaction),
        broadcastAttempts = broadcastAttempts
)
