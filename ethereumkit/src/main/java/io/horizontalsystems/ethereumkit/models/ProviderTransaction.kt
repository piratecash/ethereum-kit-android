package io.horizontalsystems.ethereumkit.models

import java.math.BigInteger

data class ProviderTransaction(
    var blockNumber: Long,
    val timestamp: Long,
    val hash: ByteArray,
    val nonce: Long,
    var blockHash: ByteArray? = null,
    var transactionIndex: Int,
    val from: Address,
    val to: Address?,
    val value: BigInteger,
    val gasLimit: Long,
    val gasPrice: Long,
    var isError: Int? = null,
    var txReceiptStatus: Int? = null,
    val input: ByteArray,
    var cumulativeGasUsed: Long? = null,
    var gasUsed: Long? = null
) {

    /** Status the explorer states outright; null when it can only be guessed from the gas. */
    val explicitFailed: Boolean?
        get() = txReceiptStatus?.let { it != 1 } ?: isError?.let { it != 0 }

    fun ethereumTransaction() = Transaction(
        hash = hash,
        timestamp = timestamp,
        isFailed = explicitFailed ?: (gasUsed == gasLimit),
        blockNumber = blockNumber,
        transactionIndex = transactionIndex,
        from = from,
        to = to,
        value = value,
        input = input,
        nonce = nonce,
        gasPrice = gasPrice,
        gasUsed = gasUsed
    )

}

data class ProviderTokenTransaction(
    var blockNumber: Long,
    val timestamp: Long,
    val hash: ByteArray,
    val nonce: Long,
    var blockHash: ByteArray,
    val from: Address,
    val contractAddress: Address,
    val to: Address,
    val value: BigInteger,

    val tokenName: String,
    val tokenSymbol: String,
    val tokenDecimal: Int,

    var transactionIndex: Int,
    val gasLimit: Long,
    val gasPrice: Long,
    var gasUsed: Long,
    var cumulativeGasUsed: Long,
    val input: ByteArray?,
    /** Sender of the transaction. `from` above is the token transfer's sender — for a swap, the pool. */
    val transactionSender: Address? = null,
    /** False when the token's decimals() call failed and [tokenDecimal] is a guess. */
    val tokenMetaResolved: Boolean = true
) {

    fun ethereumTransaction() = Transaction(
        hash = hash,
        timestamp = timestamp,
        isFailed = false,
        blockNumber = blockNumber,
        transactionIndex = transactionIndex,
        // Never `from`: that is the token transfer's sender, and passing it off as the
        // transaction's sender makes swap decorators treat the output as sent to a third party.
        from = transactionSender,
        to = null,
        value = null,
        input = input,
        nonce = nonce,
        gasPrice = gasPrice,
        gasLimit = gasLimit,
        gasUsed = gasUsed
    )

    fun eip20Event() = Eip20Event(
        hash = hash,
        blockNumber = blockNumber,
        contractAddress = contractAddress,
        from = from,
        to = to,
        value = value,
        tokenName = tokenName,
        tokenSymbol = tokenSymbol,
        tokenDecimal = tokenDecimal
    )

}

data class ProviderInternalTransaction(
    val hash: ByteArray,
    val blockNumber: Long,
    val timestamp: Long,
    val from: Address,
    val to: Address,
    val value: BigInteger,
    val traceId: String
) {

    fun internalTransaction() = InternalTransaction(
        hash = hash,
        traceId = traceId,
        blockNumber = blockNumber,
        from = from,
        to = to,
        value = value
    )

    fun ethereumTransaction() = Transaction(
        hash = hash,
        timestamp = timestamp,
        isFailed = false,
        blockNumber = blockNumber,
    )

}

data class ProviderEip721Transaction(
    val blockNumber: Long,
    val timestamp: Long,
    val hash: ByteArray,
    val nonce: Long,
    val blockHash: ByteArray,
    val transactionIndex: Int,
    val gasLimit: Long,
    val gasPrice: Long,
    val gasUsed: Long,
    val cumulativeGasUsed: Long,

    val contractAddress: Address,
    val from: Address,
    val to: Address,
    val tokenId: BigInteger,
    val tokenName: String,
    val tokenSymbol: String,
    val tokenDecimal: Int
)

data class ProviderEip1155Transaction(
    val blockNumber: Long,
    val timestamp: Long,
    val hash: ByteArray,
    val nonce: Long,
    val blockHash: ByteArray,
    val transactionIndex: Int,
    val gasLimit: Long,
    val gasPrice: Long,
    val gasUsed: Long,
    val cumulativeGasUsed: Long,

    val contractAddress: Address,
    val from: Address,
    val to: Address,
    val tokenId: BigInteger,
    val tokenValue: Int,
    val tokenName: String,
    val tokenSymbol: String
)