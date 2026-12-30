package io.horizontalsystems.merkleiokit

import io.horizontalsystems.ethereumkit.api.core.IRpcSyncer
import io.horizontalsystems.ethereumkit.api.jsonrpc.GetTransactionByHashJsonRpc
import io.horizontalsystems.ethereumkit.api.jsonrpc.GetTransactionCountJsonRpc
import io.horizontalsystems.ethereumkit.api.jsonrpc.JsonRpc
import io.horizontalsystems.ethereumkit.api.jsonrpc.models.RpcTransaction
import io.horizontalsystems.ethereumkit.core.INonceProvider
import io.horizontalsystems.ethereumkit.core.TransactionBuilder
import io.horizontalsystems.ethereumkit.core.confirmDelivery
import io.horizontalsystems.ethereumkit.core.flatMapPersisting
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.DefaultBlockParameter
import io.horizontalsystems.ethereumkit.models.RawTransaction
import io.horizontalsystems.ethereumkit.models.Signature
import io.horizontalsystems.ethereumkit.models.Transaction
import io.horizontalsystems.ethereumkit.network.BroadcastAttempts
import io.reactivex.Single
import java.util.Optional

class MerkleRpcBlockchain(
    private val address: Address,
    private val manager: MerkleTransactionHashManager,
    private val syncer: IRpcSyncer,
    private val transactionBuilder: TransactionBuilder
) : INonceProvider {

    override fun getNonce(defaultBlockParameter: DefaultBlockParameter): Single<Long> {
        // sync only if needed pending/ because others will be same with main blockchain
        if (defaultBlockParameter != DefaultBlockParameter.Pending) {
            return Single.just(0)
        }

        return syncer.single(GetTransactionCountJsonRpc(address, defaultBlockParameter))
    }

    fun send(rawTransaction: RawTransaction, signature: Signature, sourceTag: String): Single<Transaction> =
        send(rawTransaction, signature, sourceTag) { it }

    /** [afterSaved] runs in the same non-skippable step as saving the hash, once Merkle accepted the transaction. */
    internal fun <R : Any> send(
        rawTransaction: RawTransaction,
        signature: Signature,
        sourceTag: String,
        afterSaved: suspend (Transaction) -> R,
    ): Single<R> {
        val tx = transactionBuilder.transaction(rawTransaction, signature)
        val encoded = transactionBuilder.encode(rawTransaction, signature)
        val attempts = BroadcastAttempts()

        return syncer.single(MerkleSendRawTransactionJsonRpc(encoded, sourceTag, attempts))
            // Public nodes do not see a protected transaction, so only Merkle can be asked.
            .confirmDelivery(tx.hash, attempts) { transaction(tx.hash).map { it.isPresent } }
            .flatMapPersisting { txHash ->
                manager.save(MerkleTransactionHash(txHash))
                afterSaved(tx)
            }
    }

    fun transaction(transactionHash: ByteArray): Single<Optional<RpcTransaction>> {
        return syncer.single(GetTransactionByHashJsonRpc(transactionHash))
            .map { Optional.of(it) }
            .onErrorResumeNext { throwable ->
                if (throwable is JsonRpc.ResponseError.InvalidResult) {
                    Single.just(Optional.empty())
                } else {
                    Single.error(throwable)
                }
            }
    }
}
