package io.horizontalsystems.merkleiokit

import io.horizontalsystems.ethereumkit.api.jsonrpc.DataJsonRpc
import io.horizontalsystems.ethereumkit.network.BroadcastAttempts

class MerkleSendRawTransactionJsonRpc(
    @Transient val signedTransaction: ByteArray,
    @Transient val sourceTag: String,
    broadcastAttempts: BroadcastAttempts? = null
) : DataJsonRpc(
    method = "eth_sendRawTransaction",
    params = listOf(signedTransaction, sourceTag),
    broadcastAttempts = broadcastAttempts
)
