package io.horizontalsystems.ethereumkit.core

import io.horizontalsystems.ethereumkit.api.jsonrpc.JsonRpc
import io.horizontalsystems.ethereumkit.api.jsonrpc.models.RpcBlock
import io.horizontalsystems.ethereumkit.api.jsonrpc.models.RpcTransaction
import io.horizontalsystems.ethereumkit.api.jsonrpc.models.RpcTransactionReceipt
import io.horizontalsystems.ethereumkit.api.models.AccountState
import io.horizontalsystems.ethereumkit.contracts.ContractEventInstance
import io.horizontalsystems.ethereumkit.contracts.ContractMethod
import io.horizontalsystems.ethereumkit.decorations.TransactionDecoration
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.DefaultBlockParameter
import io.horizontalsystems.ethereumkit.models.Eip20Event
import io.horizontalsystems.ethereumkit.models.GasPrice
import io.horizontalsystems.ethereumkit.models.InternalTransaction
import io.horizontalsystems.ethereumkit.models.LoadedTransactions
import io.horizontalsystems.ethereumkit.models.ProviderEip1155Transaction
import io.horizontalsystems.ethereumkit.models.ProviderEip721Transaction
import io.horizontalsystems.ethereumkit.models.ProviderInternalTransaction
import io.horizontalsystems.ethereumkit.models.ProviderTokenTransaction
import io.horizontalsystems.ethereumkit.models.ProviderTransaction
import io.horizontalsystems.ethereumkit.models.RawTransactionBroadcastRecord
import io.horizontalsystems.ethereumkit.models.RawTransaction
import io.horizontalsystems.ethereumkit.models.Signature
import io.horizontalsystems.ethereumkit.models.Transaction
import io.horizontalsystems.ethereumkit.models.TransactionLog
import io.horizontalsystems.ethereumkit.models.TransactionTag
import io.reactivex.Single
import kotlinx.coroutines.flow.Flow
import java.math.BigInteger


interface IApiStorage {
    suspend fun getLastBlockHeight(): Long?
    suspend fun saveLastBlockHeight(lastBlockHeight: Long)

    suspend fun getAccountState(): AccountState?
    suspend fun saveAccountState(state: AccountState)
}

interface IBlockchain {
    val source: String
    var listener: IBlockchainListener?

    fun start()
    fun refresh()
    fun stop()
    fun syncAccountState()

    val syncState: EthereumKit.SyncState
    suspend fun storedLastBlockHeight(): Long?
    suspend fun storedAccountState(): AccountState?

    fun send(rawTransaction: RawTransaction, signature: Signature): Single<Transaction>
    fun sendRawTransaction(rawTransaction: ByteArray): Single<ByteArray>
    fun getNonce(defaultBlockParameter: DefaultBlockParameter): Single<Long>
    fun estimateGas(to: Address?, amount: BigInteger?, gasLimit: Long?, gasPrice: GasPrice?, data: ByteArray?): Single<Long>
    fun getTransactionReceipt(transactionHash: ByteArray): Single<RpcTransactionReceipt>
    fun getTransaction(transactionHash: ByteArray): Single<RpcTransaction>
    fun getBlock(blockNumber: Long): Single<RpcBlock>

    fun getLogs(address: Address?, topics: List<ByteArray?>, fromBlock: Long, toBlock: Long, pullTimestamps: Boolean): Single<List<TransactionLog>>
    fun getStorageAt(contractAddress: Address, position: ByteArray, defaultBlockParameter: DefaultBlockParameter): Single<ByteArray>
    fun getCode(address: Address, defaultBlockParameter: DefaultBlockParameter): Single<ByteArray>
    fun call(contractAddress: Address, data: ByteArray, defaultBlockParameter: DefaultBlockParameter): Single<ByteArray>

    fun <T: Any> rpcSingle(rpc: JsonRpc<T>): Single<T>
}

interface IBlockchainListener {
    fun onUpdateLastBlockHeight(lastBlockHeight: Long)
    fun onUpdateSyncState(syncState: EthereumKit.SyncState)
    fun onUpdateAccountState(accountState: AccountState)
}

interface ITransactionStorage {
    /** Runs [block] in one database transaction: every write made inside is rolled back if it throws. */
    suspend fun <R> inTransaction(block: suspend () -> R): R

    suspend fun getTransactions(hashes: List<ByteArray>): List<Transaction>
    suspend fun getTransaction(hash: ByteArray): Transaction?
    suspend fun getOldestBlockNumber(): Long?
    suspend fun getTransactionsBefore(
        tags: List<List<String>>,
        hash: ByteArray?,
        limit: Int?,
        sinceTimestamp: Long? = null,
        untilTimestamp: Long? = null
    ): List<Transaction>

    suspend fun getOldestTransactionTimestamp(tags: List<List<String>>): Long?
    suspend fun save(transactions: List<Transaction>)

    suspend fun getPendingTransactions(): List<Transaction>
    suspend fun getPendingTransactions(tags: List<List<String>>): List<Transaction>
    suspend fun getNonPendingTransactionsByNonces(from: Address, pendingTransactionNonces: List<Long>): List<Transaction>

    suspend fun getLastInternalTransaction(): InternalTransaction?
    suspend fun getInternalTransactions(): List<InternalTransaction>
    suspend fun getInternalTransactionsByHashes(hashes: List<ByteArray>): List<InternalTransaction>
    suspend fun saveInternalTransactions(internalTransactions: List<InternalTransaction>)
    suspend fun deleteInternalTransactions(hashes: List<ByteArray>)

    suspend fun saveTags(tags: List<TransactionTag>)
    suspend fun getTagNames(hash: ByteArray): List<String>
    suspend fun deleteTags(hashes: List<ByteArray>)
    suspend fun getDistinctTokenContractAddresses(): List<String>

    suspend fun getTransactionsAfter(hash: ByteArray?): List<Transaction>

    suspend fun getTransactionsWithUnknownType(account: Address, limit: Int): List<Transaction>
    suspend fun getAuthorizationCarriers(): List<Transaction>
}

interface IRawTransactionBroadcastStorage {
    suspend fun getRawTransactionBroadcast(hash: ByteArray): RawTransactionBroadcastRecord?
    suspend fun getRawTransactionBroadcasts(): List<RawTransactionBroadcastRecord>
    suspend fun addRawTransactionBroadcast(record: RawTransactionBroadcastRecord)
    suspend fun updateRawTransactionBroadcast(record: RawTransactionBroadcastRecord)
    suspend fun deleteRawTransactionBroadcast(record: RawTransactionBroadcastRecord)
}

interface IEip20Storage {
    suspend fun getLastEvent(): Eip20Event?
    suspend fun getEarliestEip20Event(): Eip20Event?
    suspend fun save(events: List<Eip20Event>)
    /** Inserts only events whose primary key is not stored yet; stored rows stay untouched. */
    suspend fun saveIfAbsent(events: List<Eip20Event>)
    suspend fun getEvents(): List<Eip20Event>
    suspend fun getEventsByHashes(hashes: List<ByteArray>): List<Eip20Event>
    /** Drops every stored event of [hashes] and stores [events] instead, atomically. */
    suspend fun replaceEventsByHashes(hashes: List<ByteArray>, events: List<Eip20Event>)
    suspend fun deleteZeroValueDuplicate(hash: ByteArray, contractAddress: Address, from: Address, to: Address)
    suspend fun getLastScannedBlock(): Long?
    suspend fun getHistoricalMinScannedBlock(): Long?
    suspend fun saveSyncBlockInfo(lastScannedBlock: Long?, historicalMinScannedBlock: Long?)

    /**
     * Where the node scan stands while the explorer has never answered. Kept apart from the cursor, or the explorer
     * would later skip the history below the scanned window.
     */
    suspend fun getNodeScannedBlock(): Long?
    suspend fun saveNodeScannedBlock(blockNumber: Long)

    /**
     * Drops the sync state when a cursor sits more than [margin] blocks above [chainHead]: such a
     * value cannot come from this chain, only from a fallback that scanned a foreign one.
     */
    suspend fun clearForeignSyncState(chainHead: Long, margin: Long): Boolean
}

interface ChainHeadProvider {
    /** Head as pushed by the RPC in this process; null until one has arrived, never the stored one. */
    val liveBlockHeight: Long?
}

interface ITransactionSyncer {
    /** False for syncers that only talk to the RPC node, so they can run without spending explorer quota. */
    val requiresExplorer: Boolean get() = true

    fun getTransactionsSingle(): Single<LoadedTransactions>

    /** The [transactions] this loader returned are stored; only now may it move its position past them. */
    suspend fun onTransactionsSaved(transactions: List<Transaction>) {}

    /** A token balance changed, so history may lack a recent transfer. */
    fun onTokenBalanceChanged() {}
}

interface IMethodDecorator {
    fun contractMethod(input: ByteArray): ContractMethod?
}

interface IEventDecorator {
    suspend fun contractEventInstancesMap(transactions: List<Transaction>): Map<String, List<ContractEventInstance>>
    fun contractEventInstances(logs: List<TransactionLog>): List<ContractEventInstance>
}

interface IExtraDecorator {
    suspend fun extra(hash: ByteArray) : Map<String, Any>
}

interface ITransactionDecorator {
    fun decoration(
        from: Address?,
        to: Address?,
        value: BigInteger?,
        contractMethod: ContractMethod?,
        internalTransactions: List<InternalTransaction>,
        eventInstances: List<ContractEventInstance>
    ): TransactionDecoration?
}

interface ITransactionProvider {
    /** Explorer hosts and last-sync facts, shown on the Blockchain Status screen. */
    val statusInfo: Map<String, Any> get() = emptyMap()

    fun getTransactions(startBlock: Long): Single<List<ProviderTransaction>>
    fun getInternalTransactions(startBlock: Long): Single<List<ProviderInternalTransaction>>
    fun getInternalTransactionsAsync(hash: ByteArray): Single<List<ProviderInternalTransaction>>
    fun getTokenTransactions(startBlock: Long): Single<List<ProviderTokenTransaction>>
    fun getEip721Transactions(startBlock: Long): Single<List<ProviderEip721Transaction>>
    fun getEip1155Transactions(startBlock: Long): Single<List<ProviderEip1155Transaction>>

    /**
     * Walks the list between the inclusive bounds from the newest block down, one page in memory. A page never
     * splits a block, and a transaction with an unreadable row is left out of it entirely. A block too large for
     * one page is skipped.
     *
     * With [requiredHash] the walk fails instead of leaving that transaction out or skipping a block.
     */
    fun getTransactionPages(startBlock: Long, endBlock: Long, requiredHash: ByteArray? = null): Flow<List<ProviderTransaction>>

    /** Pages as in [getTransactionPages]; contract creations, which have no recipient, are left out. */
    fun getInternalTransactionPages(startBlock: Long, endBlock: Long, requiredHash: ByteArray? = null): Flow<List<ProviderInternalTransaction>>

    /** Pages as in [getTransactionPages]. */
    fun getTokenTransactionPages(startBlock: Long, endBlock: Long, requiredHash: ByteArray? = null): Flow<List<ProviderTokenTransaction>>
}

interface TokenTransactionProvider {
    /***
     * Gets token transactions starting from the specified block.
     * @param startBlock The block number from which to start fetching token transactions.
     * Negative value means fetch from the latest block.
     */
    suspend fun getTokenTransactions(startBlock: Long): TokenTransactionsResult

    suspend fun getTokenTransactions(fromBlock: Long, toBlock: Long): TokenTransactionsResult

    /**
     * The same range in portions of ascending blocks; [TokenTransactionsResult.lastScannedBlock] is the last block
     * of the portion. The next one is requested only after the collector is done with the previous one.
     */
    fun scanTokenTransactions(fromBlock: Long, toBlock: Long): Flow<TokenTransactionsResult>

    suspend fun fetchBlockNumber(): Long

    data class TokenTransactionsResult(
        val transactions: List<ProviderTokenTransaction>,
        val lastScannedBlock: Long
    )
}

interface TokenScanListener {
    /** Everything up to [blockNumber] is stored, the rest is still to be scanned. */
    fun onTokenBlocksScanned(blockNumber: Long)

    /** Nothing is left to scan: the explorer covered the range, or no node is able to scan it. */
    fun onTokenScanClosed()
}

interface INonceProvider {
    fun getNonce(defaultBlockParameter: DefaultBlockParameter): Single<Long>
}
