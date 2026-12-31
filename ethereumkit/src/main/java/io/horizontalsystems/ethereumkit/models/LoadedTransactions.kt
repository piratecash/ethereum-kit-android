package io.horizontalsystems.ethereumkit.models

/** What one loader brought in one sync. [initial] is true while the loader has no stored position. */
data class LoadedTransactions(
    val transactions: List<Transaction>,
    val initial: Boolean,
    val internalTransactions: List<InternalTransaction> = emptyList()
)
