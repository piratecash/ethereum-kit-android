package io.horizontalsystems.ethereumkit.models

import java.math.BigInteger

/** A stored transaction after a re-read from the network; [changed] is false when the network confirmed every stored field. */
class RescannedTransaction(
    val transaction: FullTransaction,
    val changed: Boolean
)

/** What explorer lists say about one transaction. Null [events] or [internalTransactions] leave the stored ones alone. */
internal class TransactionReplacement(
    val transaction: Transaction,
    /** Null when no source states the status outright: a guess never replaces a stored status. */
    val explicitFailed: Boolean? = null,
    /** Only then an empty input means "no input" and not "unknown". */
    val inputListed: Boolean = false,
    val events: List<Eip20Event>? = null,
    val internalTransactions: List<InternalTransaction>? = null
) {
    val hash: ByteArray
        get() = transaction.hash

    fun appliedTo(stored: Transaction?): Transaction {
        val merged = stored?.mergedWith(transaction) ?: transaction

        return merged.copy(
            isFailed = explicitFailed ?: (stored ?: transaction).isFailed,
            replacedWith = merged.replacedWith.takeIf { explicitFailed == null },
            input = if (inputListed) transaction.input else merged.input
        )
    }
}

internal fun Transaction.mergedWith(newTx: Transaction) = Transaction(
    hash = hash,
    timestamp = newTx.timestamp,
    isFailed = isFailed || newTx.isFailed,

    blockNumber = newTx.blockNumber ?: blockNumber,
    transactionIndex = newTx.transactionIndex ?: transactionIndex,
    from = newTx.from ?: from,
    to = newTx.to ?: to,
    value = newTx.value ?: value,
    input = newTx.input.takeIf { it?.isNotEmpty() == true } ?: input,
    nonce = newTx.nonce ?: nonce,
    gasPrice = newTx.gasPrice ?: gasPrice,
    maxFeePerGas = newTx.maxFeePerGas ?: maxFeePerGas,
    maxPriorityFeePerGas = newTx.maxPriorityFeePerGas ?: maxPriorityFeePerGas,
    gasLimit = newTx.gasLimit ?: gasLimit,
    gasUsed = newTx.gasUsed ?: gasUsed,

    replacedWith = newTx.replacedWith ?: replacedWith,

    type = newTx.type ?: type,
    authorizationDelegates = newTx.authorizationDelegates ?: authorizationDelegates
)

/** The transfers with their multiplicity, without the trace ids, which every explorer numbers in its own way. */
internal fun List<InternalTransaction>.transfers(): Map<Triple<Address, Address, BigInteger>, Int> =
    groupingBy { Triple(it.from, it.to, it.value) }.eachCount()
