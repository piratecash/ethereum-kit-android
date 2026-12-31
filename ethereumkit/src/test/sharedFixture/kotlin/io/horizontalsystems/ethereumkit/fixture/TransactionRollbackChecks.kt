package io.horizontalsystems.ethereumkit.fixture

import androidx.room.execSQL
import androidx.room.useWriterConnection
import io.horizontalsystems.ethereumkit.contracts.ContractEventInstance
import io.horizontalsystems.ethereumkit.core.AccountDelegationState
import io.horizontalsystems.ethereumkit.core.IBlockchain
import io.horizontalsystems.ethereumkit.core.IEip20Storage
import io.horizontalsystems.ethereumkit.core.IEventDecorator
import io.horizontalsystems.ethereumkit.core.ITransactionProvider
import io.horizontalsystems.ethereumkit.core.ITransactionStorage
import io.horizontalsystems.ethereumkit.core.TransactionManager
import io.horizontalsystems.ethereumkit.core.TransactionRescanner
import io.horizontalsystems.ethereumkit.core.storage.Eip20Database
import io.horizontalsystems.ethereumkit.core.storage.Eip20Storage
import io.horizontalsystems.ethereumkit.core.storage.TransactionDatabase
import io.horizontalsystems.ethereumkit.core.storage.TransactionStorage
import io.horizontalsystems.ethereumkit.core.storage.TransactionSyncerStateStorage
import io.horizontalsystems.ethereumkit.decorations.DecorationManager
import io.horizontalsystems.ethereumkit.fixture.EthereumKitFixture.snapshot
import io.horizontalsystems.ethereumkit.models.ProviderInternalTransaction
import io.horizontalsystems.ethereumkit.models.Transaction
import io.horizontalsystems.ethereumkit.models.TransactionLog
import io.horizontalsystems.ethereumkit.models.TransactionTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.reflect.Proxy
import java.math.BigInteger

// Plain checks without a test framework: the fixture source set is also compiled into modules that lack one.

suspend fun assertInTransactionRollsBack(storage: ITransactionStorage) {
    val failure = IllegalStateException("after the writes")
    val stored = EthereumKitFixture.incomingTransaction
    storage.save(listOf(stored))

    val error = try {
        withContext(Dispatchers.IO + NonCancellable) {
            storage.inTransaction {
                writeEverything(storage)
                throw failure
            }
        }
        null
    } catch (error: IllegalStateException) {
        error
    }

    check(error != null && error.message == failure.message) { "Unexpected outcome: $error" }
    check(storage.getTransactionsAfter(null).map { it.snapshot() } == listOf(stored.snapshot())) { "Transactions survived the rollback" }
    check(storage.getInternalTransactions().isEmpty()) { "Internal transactions survived the rollback" }
    check(storage.getDistinctTokenContractAddresses().isEmpty()) { "Tags survived the rollback" }
}

/** A writer outside the block must neither join its transaction nor be lost with it. */
suspend fun assertInTransactionKeepsConcurrentWrite(storage: ITransactionStorage): Unit = withContext(Dispatchers.IO) {
    lateinit var concurrentWrite: Job
    try {
        storage.inTransaction {
            storage.save(listOf(EthereumKitFixture.incomingTransaction))
            concurrentWrite = this@withContext.launch { storage.save(listOf(EthereumKitFixture.failedTransaction)) }
            withContext(Dispatchers.Default) { storage.save(listOf(EthereumKitFixture.tokenTransferTransaction)) }
            error("rollback")
        }
    } catch (_: IllegalStateException) {
    }
    concurrentWrite.join()

    val stored = storage.getTransactionsAfter(null).map { it.snapshot() }
    check(stored == listOf(EthereumKitFixture.failedTransaction.snapshot())) { "Unexpected rows: $stored" }
}

suspend fun assertInTransactionCommits(storage: ITransactionStorage) {
    val seenInside = withContext(Dispatchers.IO + NonCancellable) {
        storage.inTransaction {
            writeEverything(storage)
            storage.getTransactionsAfter(null).size
        }
    }

    check(seenInside == EthereumKitFixture.transactions.size) { "The block does not read its own writes: $seenInside" }
    check(storage.getTransactionsAfter(null).size == EthereumKitFixture.transactions.size) { "Transactions were not committed" }
    check(storage.getInternalTransactions().size == 1) { "Internal transactions were not committed" }
}

/** The tags are the last write of a replacement, so losing them must undo the transfers and the row too. */
suspend fun assertFailedTagWriteUndoesReplacement(transactionDatabase: TransactionDatabase, eip20Database: Eip20Database) {
    val storage = TransactionStorage(transactionDatabase)
    val stored = EthereumKitFixture.incomingTransaction
    val storedTransfer = EthereumKitFixture.internalTransaction
    storage.save(listOf(stored))
    storage.saveInternalTransactions(listOf(storedTransfer))
    storage.saveTags(listOf(TransactionTag(TransactionTag.SWAP, stored.hash)))
    transactionDatabase.useWriterConnection {
        it.execSQL("CREATE TRIGGER failing BEFORE INSERT ON `TransactionTag` BEGIN SELECT RAISE(ABORT, 'disk failure'); END")
    }
    val listedTransfer = ProviderInternalTransaction(
        stored.hash, storedTransfer.blockNumber, stored.timestamp + 1, storedTransfer.from, storedTransfer.to, BigInteger("43"), "7"
    )

    val error = try {
        rescanner(transactionDatabase, Eip20Storage(eip20Database), listedTransfer).rescanHistory()
        null
    } catch (error: Exception) {
        error
    }

    check(error?.message.orEmpty().contains("disk failure")) { "Unexpected outcome: $error" }
    val tags = storage.getTagNames(stored.hash)
    check(tags == listOf(TransactionTag.SWAP)) { "Tags survived the rollback: $tags" }
    val transfers = storage.getInternalTransactions().map { it.snapshot() }
    check(transfers == listOf(storedTransfer.snapshot())) { "Internal transactions survived the rollback: $transfers" }
    val rows = storage.getTransactionsAfter(null).map { it.snapshot() }
    check(rows == listOf(stored.snapshot())) { "Transactions survived the rollback: $rows" }
}

private fun rescanner(
    database: TransactionDatabase,
    eip20Storage: IEip20Storage,
    listedTransfer: ProviderInternalTransaction
): TransactionRescanner {
    val storage = TransactionStorage(database)
    val decorationManager = DecorationManager(EthereumKitFixture.account, storage, AccountDelegationState()).apply {
        addEventDecorator(OtherDatabaseDecorator(eip20Storage))
    }
    val provider = stub<ITransactionProvider>("getInternalTransactionPages", flowOf(listOf(listedTransfer)))
    val blockchain = stub<IBlockchain>()
    val manager = TransactionManager(EthereumKitFixture.account, storage, decorationManager, blockchain, provider)

    return TransactionRescanner(blockchain, provider, manager, storage, TransactionSyncerStateStorage(database), eip20Storage)
}

/** Reads a database of its own, as the token decorators do. */
private class OtherDatabaseDecorator(private val storage: IEip20Storage) : IEventDecorator {
    override suspend fun contractEventInstancesMap(transactions: List<Transaction>): Map<String, List<ContractEventInstance>> {
        storage.getEventsByHashes(transactions.map { it.hash })
        return emptyMap()
    }

    override fun contractEventInstances(logs: List<TransactionLog>): List<ContractEventInstance> = emptyList()
}

private inline fun <reified T : Any> stub(methodName: String? = null, result: Any? = null): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        if (method.name == methodName) result else error("Unexpected call of ${method.name}")
    } as T

private suspend fun writeEverything(storage: ITransactionStorage) {
    storage.saveInternalTransactions(listOf(EthereumKitFixture.internalTransaction))
    storage.save(EthereumKitFixture.transactions.map { it.copy(timestamp = it.timestamp + 1) })
    storage.saveTags(EthereumKitFixture.tags)
}
