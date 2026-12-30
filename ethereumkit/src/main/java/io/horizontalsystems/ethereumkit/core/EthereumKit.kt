package io.horizontalsystems.ethereumkit.core

import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import io.horizontalsystems.databasenaming.DatabaseNameResolver
import io.horizontalsystems.ethereumkit.PlatformContext
import io.horizontalsystems.ethereumkit.api.core.ApiRpcSyncer
import io.horizontalsystems.ethereumkit.api.core.IRpcSyncer
import io.horizontalsystems.ethereumkit.api.core.NodeWebSocket
import io.horizontalsystems.ethereumkit.api.core.RpcBlockchain
import io.horizontalsystems.ethereumkit.api.core.WebSocketRpcSyncer
import io.horizontalsystems.ethereumkit.api.jsonrpc.JsonRpc
import io.horizontalsystems.ethereumkit.api.jsonrpc.models.RpcBlock
import io.horizontalsystems.ethereumkit.api.jsonrpc.models.RpcTransaction
import io.horizontalsystems.ethereumkit.api.jsonrpc.models.RpcTransactionReceipt
import io.horizontalsystems.ethereumkit.api.models.AccountState
import io.horizontalsystems.ethereumkit.api.models.EthereumKitState
import io.horizontalsystems.ethereumkit.api.storage.ApiStorage
import io.horizontalsystems.ethereumkit.core.signer.Signer
import io.horizontalsystems.ethereumkit.core.storage.Eip20Storage
import io.horizontalsystems.ethereumkit.core.storage.TransactionStorage
import io.horizontalsystems.ethereumkit.core.storage.TransactionSyncSourceStorage
import io.horizontalsystems.ethereumkit.core.storage.TransactionSyncerStateStorage
import io.horizontalsystems.ethereumkit.crypto.CryptoUtils
import io.horizontalsystems.ethereumkit.crypto.InternalBouncyCastleProvider
import io.horizontalsystems.ethereumkit.database.EthereumKitDatabases
import io.horizontalsystems.ethereumkit.decorations.DecorationManager
import io.horizontalsystems.ethereumkit.decorations.EthereumDecorator
import io.horizontalsystems.ethereumkit.decorations.TransactionDecoration
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.Chain
import io.horizontalsystems.ethereumkit.models.DefaultBlockParameter
import io.horizontalsystems.ethereumkit.models.FullTransaction
import io.horizontalsystems.ethereumkit.models.GasPrice
import io.horizontalsystems.ethereumkit.models.RawTransaction
import io.horizontalsystems.ethereumkit.models.RawTransactionBroadcastResult
import io.horizontalsystems.ethereumkit.models.RescannedTransaction
import io.horizontalsystems.ethereumkit.models.RpcSource
import io.horizontalsystems.ethereumkit.models.Signature
import io.horizontalsystems.ethereumkit.models.SignedRawTransaction
import io.horizontalsystems.ethereumkit.models.TransactionData
import io.horizontalsystems.ethereumkit.models.TransactionLog
import io.horizontalsystems.ethereumkit.models.TransactionSource
import io.horizontalsystems.ethereumkit.network.AddressTypeAdapter
import io.horizontalsystems.ethereumkit.network.BigIntegerTypeAdapter
import io.horizontalsystems.ethereumkit.network.ByteArrayTypeAdapter
import io.horizontalsystems.ethereumkit.network.ConnectionManager
import io.horizontalsystems.ethereumkit.network.DefaultBlockParameterTypeAdapter
import io.horizontalsystems.ethereumkit.network.EtherscanService
import io.horizontalsystems.ethereumkit.network.IntTypeAdapter
import io.horizontalsystems.ethereumkit.network.LongTypeAdapter
import io.horizontalsystems.ethereumkit.network.OptionalTypeAdapter
import io.horizontalsystems.ethereumkit.transactionsyncers.DelegationSyncer
import io.horizontalsystems.ethereumkit.transactionsyncers.EthereumTransactionSyncer
import io.horizontalsystems.ethereumkit.transactionsyncers.ExplorerSyncScheduler
import io.horizontalsystems.ethereumkit.transactionsyncers.ExplorerSyncScheduler.Reason
import io.horizontalsystems.ethereumkit.transactionsyncers.InternalTransactionSyncer
import io.horizontalsystems.ethereumkit.transactionsyncers.PendingTransactionSyncer
import io.horizontalsystems.ethereumkit.transactionsyncers.TransactionSyncManager
import io.horizontalsystems.hdwalletkit.Mnemonic
import io.horizontalsystems.sqlcipher.room.DatabaseKeyMismatchException
import io.horizontalsystems.sqlcipher.room.DatabaseMigrationConflictException
import io.horizontalsystems.sqlcipher.room.DatabaseMigrationInProgressException
import io.horizontalsystems.sqlcipher.room.DatabaseMigrationRequiredException
import io.horizontalsystems.sqlcipher.room.DatabaseMigrationResult
import io.horizontalsystems.sqlcipher.room.InsufficientDatabaseMigrationSpaceException
import io.reactivex.BackpressureStrategy
import io.reactivex.Flowable
import io.reactivex.Single
import io.reactivex.disposables.CompositeDisposable
import io.reactivex.disposables.Disposable
import io.reactivex.disposables.SerialDisposable
import io.reactivex.schedulers.Schedulers
import io.reactivex.subjects.PublishSubject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.rx2.rxMaybe
import okhttp3.EventListener
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.math.BigInteger
import java.net.URI
import java.security.Security
import java.util.Objects
import java.util.Optional
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal fun signedRawTransaction(
    rawTransaction: RawTransaction,
    signature: Signature,
    chainId: Int,
): SignedRawTransaction {
    val encoded = TransactionBuilder.encode(rawTransaction, signature, chainId)
    return SignedRawTransaction(
        raw = encoded,
        hash = CryptoUtils.sha3(encoded),
    )
}

class EthereumKit(
    private val blockchain: IBlockchain,
    private val nonceProvider: NonceProvider,
    val transactionManager: TransactionManager,
    private val transactionSyncManager: TransactionSyncManager,
    private val scheduler: ExplorerSyncScheduler,
    val connectionManager: ConnectionManager,
    private val address: Address,
    val chain: Chain,
    val walletId: String,
    val transactionProvider: ITransactionProvider,
    val ownChainRpcSource: RpcSource.Http?,
    val fallbackHistoryBlockWindow: Long,
    val eip20Storage: IEip20Storage,
    private val decorationManager: DecorationManager,
    scanHistoricalEip20Requested: Boolean,
    val transactionSyncSourceStorage: TransactionSyncSourceStorage,
    private val rawTransactionBroadcaster: RawTransactionBroadcaster,
    private val transactionRescanner: TransactionRescanner,
    lastScannedBlock: Long?,
    private val state: EthereumKitState = EthereumKitState(),
    val eventListenerFactory: EventListener.Factory? = null,
    val nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
) : IBlockchainListener, ChainHeadProvider {

    /** Scanning ERC-20 logs needs HTTP RPC endpoints, which a WebSocket source does not provide. */
    val scanHistoricalEip20: Boolean = scanHistoricalEip20Requested && ownChainRpcSource != null

    private val log = kitLogger(chain.id)
    private val disposables = CompositeDisposable()

    // Authority to do network work for the current run. stopInternal() disposes it, so a callback
    // that read `started` before the pause registers into a disposed container instead of running.
    @Volatile
    private var runDisposables = CompositeDisposable()

    // A completed subscription still reports itself undisposed, so in-flight has to be tracked apart
    // from the lifecycle-owned disposable, or the first retry would suppress every later one.
    private val rawRetryInFlight = AtomicBoolean(false)

    // Only a head pushed by the RPC proves where the chain is; the stored one can be days old and
    // would make a legitimate ERC-20 cursor look foreign.
    private val liveHead = AtomicReference<Long?>(null)

    override val liveBlockHeight: Long?
        get() = liveHead.get()

    private val lastBlockHeightSubject = PublishSubject.create<Long>()
    private val syncStateSubject = PublishSubject.create<SyncState>()
    private val accountStateSubject = PublishSubject.create<AccountState>()
    private val accountStatePollSubject = PublishSubject.create<Unit>()

    val defaultGasLimit: Long = 21_000
    private val defaultMinAmount: BigInteger = BigInteger.ONE

    private val started = AtomicBoolean(false)

    val isStarted: Boolean
        get() = started.get()

    sealed class HistoricalSyncState {
        object Idle : HistoricalSyncState()
        object Completed : HistoricalSyncState()
        data class Syncing(val startBlock: Long, val currentBlock: Long) : HistoricalSyncState() {
            val blocksRemaining: Long get() = currentBlock
            val progress: Double get() = if (startBlock > 0) (startBlock - currentBlock).toDouble() / startBlock else 0.0
        }
    }

    sealed class ForwardSyncState {
        object Idle : ForwardSyncState()
        data class Syncing(
            val lastSyncedTip: Long,
            val chainTipBlock: Long
        ) : ForwardSyncState() {
            val blocksRemaining: Long get() = chainTipBlock - lastSyncedTip
        }
    }

    interface HistoricalSyncer {
        var isEnabled: Boolean
        val syncState: StateFlow<HistoricalSyncState>
        fun start()
        fun stop()
    }

    private var historicalSyncer: HistoricalSyncer? = null

    private val _idleHistoricalState = MutableStateFlow<HistoricalSyncState>(HistoricalSyncState.Idle)

    val historicalSyncState: StateFlow<HistoricalSyncState>
        get() = historicalSyncer?.syncState ?: _idleHistoricalState

    private val _forwardSyncState = MutableStateFlow<ForwardSyncState>(ForwardSyncState.Idle)
    val forwardSyncState: StateFlow<ForwardSyncState> get() = _forwardSyncState

    private var lastForwardSyncTip: Long = lastScannedBlock ?: 0L

    init {
        transactionManager.fullTransactionsAsync
            .subscribeOn(Schedulers.io())
            .subscribe {
                // A response arriving after pauseNetwork() must not put the kit back on the network.
                if (started.get()) {
                    blockchain.syncAccountState()
                }
            }.let {
                disposables.add(it)
            }

        // Start historical syncer only if initial sync returned no ERC20 transactions
        if (scanHistoricalEip20) {
            val gate = SerialDisposable()
            disposables.add(gate)
            gate.set(
                transactionSyncManager.syncStateAsync
                    // This subscription outlives pauseNetwork(), so a Synced published while paused
                    // must not decide anything — the next sync after resume gets to start historical.
                    .filter { it is SyncState.Synced && started.get() }
                    .subscribeOn(Schedulers.io())
                    .concatMapMaybe { rxMaybe(rxIoDispatcher) { historicalSyncDecision() } }
                    .subscribe { decision -> decideHistoricalSync(gate, decision) }
            )
        }

        // Clear forward sync gap indicator when tx sync completes
        transactionSyncManager.syncStateAsync
            .filter { it is SyncState.Synced || it is SyncState.NotSynced }
            .subscribeOn(Schedulers.io())
            .subscribe { syncState ->
                scheduler.markSyncFinished()

                if (syncState is SyncState.Synced) {
                    // Advance tip to chain height — gap resolves to 0 on next recompute
                    state.lastBlockHeight?.let { lastForwardSyncTip = it }
                    state.lastBlockHeight?.let { updateForwardSyncState(it) }
                } else {
                    // On error: clear indicator directly without advancing tip.
                    // Tip stays old so the gap will reappear on next onUpdateLastBlockHeight
                    // (which triggers a retry). This is correct: the gap IS still there.
                    _forwardSyncState.value = ForwardSyncState.Idle
                }

                if (started.get()) runDeferredSync()
            }.let {
                disposables.add(it)
            }
    }

    private class HistoricalSyncDecision(
        val lastScannedBlock: Long,
        val historicalMin: Long?,
        val shouldStartHistorical: Boolean
    )

    /**
     * A swallowed explorer error also publishes Synced, so an absent cursor is no evidence: the
     * decision waits for a token sync that actually reached a source.
     */
    private suspend fun historicalSyncDecision(): HistoricalSyncDecision? {
        val lastScannedBlock = eip20Storage.getLastScannedBlock() ?: return null

        val historicalMin = eip20Storage.getHistoricalMinScannedBlock()
        val shouldStartHistorical = when {
            // Historical sync in progress (partial) - resume it
            historicalMin != null && historicalMin > 0 -> true
            // No events at all - start historical
            eip20Storage.getLastEvent() == null -> true
            // Complete historical sync (reached 0) or Etherscan provided data
            else -> false
        }
        return HistoricalSyncDecision(lastScannedBlock, historicalMin, shouldStartHistorical)
    }

    // Every read is done by now: the gate disposes the subscription that ran them.
    private fun decideHistoricalSync(gate: Disposable, decision: HistoricalSyncDecision) {
        gate.dispose()

        val historicalMin = decision.historicalMin
        if (!decision.shouldStartHistorical) {
            log.d { "Historical sync not needed (historicalMin=$historicalMin, lastScannedBlock=${decision.lastScannedBlock})" }
            return
        }

        // The gate is closed for good, so eligibility must be committed even when paused —
        // otherwise resume() would find isEnabled false and this kit would never run historical
        // sync again. Only the start is lifecycle-bound.
        historicalSyncer?.isEnabled = true
        if (!started.get()) return

        log.d { "Starting historical sync (historicalMin=$historicalMin)" }
        historicalSyncer?.start()
    }

    val lastBlockHeight: Long?
        get() = state.lastBlockHeight

    val accountState: AccountState?
        get() = state.accountState

    val syncState: SyncState
        get() = blockchain.syncState

    val transactionsSyncState: SyncState
        get() = transactionSyncManager.syncState

    val receiveAddress: Address
        get() = address

    val lastBlockHeightFlowable: Flowable<Long>
        get() = lastBlockHeightSubject.toFlowable(BackpressureStrategy.BUFFER)

    val syncStateFlowable: Flowable<SyncState>
        get() = syncStateSubject.toFlowable(BackpressureStrategy.BUFFER)

    val transactionsSyncStateFlowable: Flowable<SyncState>
        get() = transactionSyncManager.syncStateAsync

    val accountStateFlowable: Flowable<AccountState>
        get() = accountStateSubject.toFlowable(BackpressureStrategy.BUFFER)

    /** Emits when the kit polled the RPC account state, so token kits can refresh their balance. */
    val accountStatePollFlowable: Flowable<Unit>
        get() = accountStatePollSubject.toFlowable(BackpressureStrategy.LATEST)

    val allTransactionsFlowable: Flowable<Pair<List<FullTransaction>, Boolean>>
        get() = transactionManager.fullTransactionsAsync

    /**
     * Emits after every [rescanHistory] or [rescanTransaction] that may have written something, a failed one
     * included. The transaction flowables stay silent about rescans, so anything showing history has to be read
     * again on it.
     */
    val rescannedFlow: Flow<Unit>
        get() = transactionRescanner.rescannedFlow

    fun start() {
        if (!started.compareAndSet(false, true))
            return

        if (runDisposables.isDisposed) {
            runDisposables = CompositeDisposable()
        }
        blockchain.start()
        transactionSyncManager.resume()
        runFullSync("start")
        retryRawTransactionBroadcasts()
        // Initially the historical syncer is started conditionally after sync completes (see init
        // block); on a restart that one-shot subscription is gone, so resume it here.
        if (historicalSyncer?.isEnabled == true) {
            historicalSyncer?.start()
        }
    }

    fun stop() {
        stopInternal(clearState = true)
    }

    /**
     * Stops all network activity but keeps the cached balance and block height readable.
     * Resume with [start].
     */
    fun pauseNetwork() {
        stopInternal(clearState = false)
    }

    private fun stopInternal(clearState: Boolean) {
        started.set(false)
        runDisposables.dispose()
        rawRetryInFlight.set(false)
        historicalSyncer?.stop()
        transactionSyncManager.pause()
        blockchain.stop()
        scheduler.reset()
        if (clearState) {
            state.clear()
        }
    }

    /** Re-reads the locally stored balance and block height after a [stop] that cleared them. */
    suspend fun attachLocalState() {
        blockchain.storedLastBlockHeight()?.let { onUpdateLastBlockHeight(it) }
        blockchain.storedAccountState()?.let { onUpdateAccountState(it) }
    }

    fun refresh() {
        // Only start() resumes networking: refresh() must not revive a syncer stop() left NotReady.
        if (!started.get()) return

        blockchain.refresh()
        syncTransactions()
        retryRawTransactionBroadcasts()
    }

    /** Asks the explorer for history on a user action (screen opened, pull-to-refresh). */
    fun syncTransactions() {
        if (!started.get()) return

        requestFullSync(Reason.Manual)
    }

    fun onTokenBalanceChanged() {
        if (!started.get()) return

        transactionSyncManager.onTokenBalanceChanged()
        requestFullSync(Reason.TokenBalanceChanged)
    }

    fun getNonce(defaultBlockParameter: DefaultBlockParameter): Single<Long> {
        return nonceProvider.getNonce(defaultBlockParameter)
    }

    fun getFullTransactionsFlowable(tags: List<List<String>>): Flowable<List<FullTransaction>> {
        return transactionManager.getFullTransactionsFlowable(tags)
    }

    fun getFullTransactionsAsync(
        tags: List<List<String>>,
        fromHash: ByteArray? = null,
        limit: Int? = null,
        sinceTimestamp: Long? = null,
        untilTimestamp: Long? = null
    ): Single<List<FullTransaction>> {
        return transactionManager.getFullTransactionsAsync(tags, fromHash, limit, sinceTimestamp, untilTimestamp)
    }

    suspend fun getOldestTransactionTimestamp(tags: List<List<String>>): Long? {
        return transactionManager.getOldestTransactionTimestamp(tags)
    }

    suspend fun getPendingFullTransactions(tags: List<List<String>>): List<FullTransaction> {
        return transactionManager.getPendingFullTransactions(tags)
    }

    suspend fun getFullTransactions(hashes: List<ByteArray>): List<FullTransaction> {
        return transactionManager.getFullTransactions(hashes)
    }

    /**
     * Downloads the already synced part of the history again and replaces the stored data with it. Newer and
     * older transactions are left to ordinary sync. Throws when the explorers fail; what was loaded by then stays.
     */
    suspend fun rescanHistory() = transactionRescanner.rescanHistory()

    /**
     * Re-reads one stored transaction from the node and the explorers; null when the wallet does not store [hash].
     * Throws and leaves the stored data alone when the transaction is stored as pending, the node has no receipt
     * yet, the explorers do not list the transaction or its data is incomplete.
     */
    suspend fun rescanTransaction(hash: ByteArray): RescannedTransaction? = transactionRescanner.rescanTransaction(hash)

    fun getFullTransactionSingle(hash: ByteArray): Single<FullTransaction> {
        return transactionManager.getFullTransactionSingle(hash)
    }

    fun getFullTransactionsAfterSingle(hash: ByteArray?): Single<List<FullTransaction>> {
        return transactionManager.getFullTransactionsAfterSingle(hash)
    }

    fun estimateGas(to: Address?, value: BigInteger, gasPrice: GasPrice): Single<Long> {
        // without address - provide default gas limit
        if (to == null) {
            return Single.just(defaultGasLimit)
        }

        // if amount is 0 - set default minimum amount
        val resolvedAmount = if (value == BigInteger.ZERO) defaultMinAmount else value

        return blockchain.estimateGas(to, resolvedAmount, chain.gasLimit, gasPrice, null)
    }

    fun estimateGas(
        to: Address?,
        value: BigInteger?,
        gasPrice: GasPrice?,
        data: ByteArray?
    ): Single<Long> {
        return blockchain.estimateGas(to, value, chain.gasLimit, gasPrice, data)
    }

    fun estimateGas(transactionData: TransactionData, gasPrice: GasPrice? = null): Single<Long> {
        return estimateGas(
            transactionData.to,
            transactionData.value,
            gasPrice,
            transactionData.input
        )
    }

    fun rawTransaction(
        transactionData: TransactionData,
        gasPrice: GasPrice,
        gasLimit: Long,
        nonce: Long? = null
    ): Single<RawTransaction> {
        return rawTransaction(
            address = transactionData.to,
            value = transactionData.value,
            transactionInput = transactionData.input,
            gasPrice = gasPrice,
            gasLimit = gasLimit,
            nonce = nonce
        )
    }

    fun rawTransaction(
        address: Address,
        value: BigInteger,
        transactionInput: ByteArray = byteArrayOf(),
        gasPrice: GasPrice,
        gasLimit: Long,
        nonce: Long? = null
    ): Single<RawTransaction> {
        val nonceSingle =
            nonce?.let { Single.just(it) } ?: nonceProvider.getNonce(DefaultBlockParameter.Pending)

        return nonceSingle.flatMap { nonce ->
            Single.just(RawTransaction(gasPrice, gasLimit, address, value, nonce, transactionInput))
        }
    }

    fun send(rawTransaction: RawTransaction, signature: Signature): Single<FullTransaction> {
        return blockchain.send(rawTransaction, signature)
            .flatMapPersisting { transaction ->
                try {
                    transactionManager.handle(listOf(transaction)).first()
                } catch (error: Throwable) {
                    // The network has already accepted it, so this must not look like a failed send.
                    throw BroadcastUnconfirmed(transaction.hash, error)
                }
            }
    }

    fun signedRawTransaction(
        rawTransaction: RawTransaction,
        signature: Signature
    ): SignedRawTransaction {
        return signedRawTransaction(rawTransaction, signature, chain.id)
    }

    fun broadcastRawTransaction(rawTransactionHex: String): Single<RawTransactionBroadcastResult> {
        return Single.defer { broadcastRawTransaction(rawTransactionHex.strictHexToByteArray()) }
    }

    fun broadcastRawTransaction(rawTransaction: ByteArray): Single<RawTransactionBroadcastResult> {
        return rawTransactionBroadcaster.broadcast(rawTransaction)
    }

    fun decorate(transactionData: TransactionData): TransactionDecoration? {
        return decorationManager.decorateTransaction(address, transactionData)
    }

    fun transferTransactionData(address: Address, value: BigInteger): TransactionData {
        return transactionManager.etherTransferTransactionData(address = address, value = value)
    }

    fun getLogs(
        address: Address?,
        topics: List<ByteArray?>,
        fromBlock: Long,
        toBlock: Long,
        pullTimestamps: Boolean
    ): Single<List<TransactionLog>> {
        return blockchain.getLogs(address, topics, fromBlock, toBlock, pullTimestamps)
    }

    fun getStorageAt(
        contractAddress: Address,
        position: ByteArray,
        defaultBlockParameter: DefaultBlockParameter
    ): Single<ByteArray> {
        return blockchain.getStorageAt(contractAddress, position, defaultBlockParameter)
    }

    fun call(
        contractAddress: Address,
        data: ByteArray,
        defaultBlockParameter: DefaultBlockParameter = DefaultBlockParameter.Latest
    ): Single<ByteArray> {
        return blockchain.call(contractAddress, data, defaultBlockParameter)
    }

    fun debugInfo(): String {
        val lines = mutableListOf<String>()
        lines.add("ADDRESS: $address")
        return lines.joinToString { "\n" }
    }

    fun statusInfo(): Map<String, Any> {
        val statusInfo = LinkedHashMap<String, Any>()

        statusInfo["Last Block Height"] = state.lastBlockHeight ?: "N/A"
        statusInfo["Sync State"] = blockchain.syncState.toString()
        statusInfo["Blockchain source"] = blockchain.source
        statusInfo.putAll(transactionProvider.statusInfo)
        statusInfo["Transactions Sync State"] = transactionSyncManager.syncState.toString()
        statusInfo["Last History Sync"] = scheduler.lastFullSyncStartedAt?.toString() ?: "N/A"

        return statusInfo
    }

    suspend fun getTagTokenContractAddresses(): List<String> {
        return transactionManager.getDistinctTokenContractAddresses()
    }

    //
    //IBlockchainListener
    //

    private fun updateForwardSyncState(chainTip: Long) {
        _forwardSyncState.value = computeForwardSyncState(chain, lastForwardSyncTip, chainTip)
    }

    private fun requestFullSync(reason: Reason) {
        val decision = scheduler.request(reason)
        if (decision == ExplorerSyncScheduler.Decision.RunNow) {
            runFullSync(reason.name)
        } else {
            log.d { "explorer sync $decision: ${reason.name}" }
        }
    }

    private fun runDeferredSync() {
        scheduler.consumePending()?.let { runFullSync(it.name) }
    }

    /** The only entry to a full sync: every floor re-arms from the start of the last real run. */
    private fun runFullSync(reason: String) {
        log.d { "explorer sync: $reason" }
        scheduler.markSyncStarted()
        transactionSyncManager.sync()
    }

    private fun retryRawTransactionBroadcasts() {
        if (!rawRetryInFlight.compareAndSet(false, true)) return

        // Claim ownership before subscribing: add() fails on an already-disposed container, so the
        // broadcast can no longer start from a subscription pauseNetwork() was unable to reach.
        val run = SerialDisposable()
        if (!runDisposables.add(run)) {
            rawRetryInFlight.set(false)
            return
        }

        Single
            .defer {
                // Re-checked on the worker thread, where the broadcast actually starts, so a pause
                // that raced the guard above still stops a signed transaction from leaving the device.
                if (run.isDisposed) Single.never() else rawTransactionBroadcaster.retryQueued()
            }
            .subscribeOn(Schedulers.io())
            .doFinally { rawRetryInFlight.set(false) }
            // subscribe() schedules the work before it returns the disposable; onSubscribe hands it
            // over while the caller still owns the chain, so a pause can never miss it.
            .doOnSubscribe { run.set(it) }
            .subscribe({}, { error ->
                log.w(error) { "Raw transaction broadcast retry failed." }
            })
    }

    override fun onUpdateLastBlockHeight(lastBlockHeight: Long) {
        // attachLocalState() replays the stored height through here, so only a running kit records
        // the value as a live head.
        if (started.get()) liveHead.set(lastBlockHeight)

        if (state.lastBlockHeight == lastBlockHeight)
            return

        state.lastBlockHeight = lastBlockHeight
        lastBlockHeightSubject.onNext(lastBlockHeight)
        updateForwardSyncState(lastBlockHeight)

        if (!started.get()) return

        if (scheduler.shouldPollAccountState()) {
            blockchain.syncAccountState()
            accountStatePollSubject.onNext(Unit)
            transactionSyncManager.syncRpcOnly()
        }

        if (_forwardSyncState.value is ForwardSyncState.Syncing) {
            requestFullSync(Reason.ForwardGap)
        }
        requestFullSync(Reason.Periodic)
        runDeferredSync()

        retryRawTransactionBroadcasts()
    }

    override fun onUpdateSyncState(syncState: SyncState) {
        syncStateSubject.onNext(syncState)
        if (syncState is SyncState.Synced) {
            retryRawTransactionBroadcasts()
        }
    }

    override fun onUpdateAccountState(accountState: AccountState) {
        if (state.accountState == accountState) return

        state.accountState = accountState
        accountStateSubject.onNext(accountState)

        if (started.get()) requestFullSync(Reason.BalanceChanged)
    }

    fun addTransactionSyncer(transactionSyncer: ITransactionSyncer) {
        transactionSyncManager.add(transactionSyncer)
    }

    fun setHistoricalSyncer(syncer: HistoricalSyncer) {
        historicalSyncer = syncer
    }

    fun addNonceProvider(provider: INonceProvider) {
        nonceProvider.addProvider(provider)
    }

    fun addExtraDecorator(decorator: IExtraDecorator) {
        decorationManager.addExtraDecorator(decorator)
    }

    fun addMethodDecorator(decorator: IMethodDecorator) {
        decorationManager.addMethodDecorator(decorator)
    }

    fun addEventDecorator(decorator: IEventDecorator) {
        decorationManager.addEventDecorator(decorator)
    }

    fun addTransactionDecorator(decorator: ITransactionDecorator) {
        decorationManager.addTransactionDecorator(decorator)
    }

    internal fun <T : Any> rpcSingle(rpc: JsonRpc<T>): Single<T> {
        return blockchain.rpcSingle(rpc)
    }

    sealed class SyncState {
        class Synced : SyncState()
        class NotSynced(val error: Throwable) : SyncState()
        class Syncing(val progress: Double? = null) : SyncState()

        override fun toString(): String = when (this) {
            is Syncing -> "Syncing ${progress?.let { "${it * 100}" } ?: ""}"
            is NotSynced -> "NotSynced ${error.javaClass.simpleName} - message: ${error.message}"
            else -> this.javaClass.simpleName
        }

        override fun equals(other: Any?): Boolean {
            if (other !is SyncState)
                return false

            if (other.javaClass != this.javaClass)
                return false

            if (other is Syncing && this is Syncing) {
                return other.progress == this.progress
            }

            return true
        }

        override fun hashCode(): Int {
            if (this is Syncing) {
                return Objects.hashCode(this.progress)
            }
            return Objects.hashCode(this.javaClass.name)
        }
    }

    open class SyncError : Exception() {
        class NotStarted : SyncError()
        class NoNetworkConnection : SyncError()
    }

    /** The transaction may have reached the network although [send] failed: it must not be sent again as a new one. */
    class BroadcastUnconfirmed(
        val transactionHash: ByteArray,
        cause: Throwable
    ) : Exception("Broadcast of ${transactionHash.toHexString()} unconfirmed", cause)

    companion object {

        const val BLOCKS_PER_HOUR = 1200L
        const val DEFAULT_FALLBACK_HISTORY_BLOCK_WINDOW = 6 * 24 * BLOCKS_PER_HOUR
        // ~5 min on BSC at ~0.75s/block; must exceed the scheduler's periodic interval.
        const val FORWARD_GAP_THRESHOLD = 400L

        fun computeForwardSyncState(
            chain: Chain,
            lastForwardSyncTip: Long,
            chainTip: Long
        ): ForwardSyncState {
            if (chain != Chain.BinanceSmartChain) return ForwardSyncState.Idle
            if (lastForwardSyncTip == 0L) return ForwardSyncState.Idle
            val gap = chainTip - lastForwardSyncTip
            return if (gap > FORWARD_GAP_THRESHOLD) {
                ForwardSyncState.Syncing(lastForwardSyncTip, chainTip)
            } else {
                ForwardSyncState.Idle
            }
        }

        val gson = GsonBuilder()
            .setLenient()
            .registerTypeAdapter(BigInteger::class.java, BigIntegerTypeAdapter())
            .registerTypeAdapter(Long::class.java, LongTypeAdapter())
            .registerTypeAdapter(object : TypeToken<Long?>() {}.type, LongTypeAdapter())
            .registerTypeAdapter(Int::class.java, IntTypeAdapter())
            .registerTypeAdapter(ByteArray::class.java, ByteArrayTypeAdapter())
            .registerTypeAdapter(Address::class.java, AddressTypeAdapter())
            .registerTypeHierarchyAdapter(
                DefaultBlockParameter::class.java,
                DefaultBlockParameterTypeAdapter()
            )
            .registerTypeAdapter(
                object : TypeToken<Optional<RpcTransaction>>() {}.type,
                OptionalTypeAdapter<RpcTransaction>(RpcTransaction::class.java)
            )
            .registerTypeAdapter(
                object : TypeToken<Optional<RpcTransactionReceipt>>() {}.type,
                OptionalTypeAdapter<RpcTransactionReceipt>(RpcTransactionReceipt::class.java)
            )
            .registerTypeAdapter(
                object : TypeToken<Optional<RpcBlock>>() {}.type,
                OptionalTypeAdapter<RpcBlock>(RpcBlock::class.java)
            )
            .create()

        fun call(
            rpcSource: RpcSource,
            contractAddress: Address,
            data: ByteArray,
            defaultBlockParameter: DefaultBlockParameter = DefaultBlockParameter.Latest
        ): Single<ByteArray> {
            val rpcApiProvider = RpcApiProviderFactory.nodeApiProvider(rpcSource)
            val rpc = RpcBlockchain.callRpc(contractAddress, data, defaultBlockParameter)
            return rpcApiProvider.single(rpc)
        }

        fun estimateGas(
            rpcSource: RpcSource,
            chain: Chain,
            from: Address,
            to: Address?,
            value: BigInteger?,
            gasPrice: GasPrice,
            data: ByteArray?
        ): Single<Long> {
            return RpcBlockchain.estimateGas(
                rpcSource,
                from,
                to,
                value,
                chain.gasLimit,
                gasPrice,
                data
            )
        }

        fun estimateGas(
            rpcSource: RpcSource,
            chain: Chain,
            from: Address,
            transactionData: TransactionData,
            gasPrice: GasPrice
        ): Single<Long> {
            return estimateGas(
                rpcSource,
                chain,
                from,
                transactionData.to,
                transactionData.value,
                gasPrice,
                transactionData.input
            )
        }

        fun init() {
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
            Security.addProvider(InternalBouncyCastleProvider.getInstance())
        }

        /** Same as the address overload; [databaseKey] and the failures are documented there. */
        suspend fun getInstance(
            application: PlatformContext,
            words: List<String>,
            passphrase: String = "",
            chain: Chain,
            rpcSource: RpcSource,
            transactionSource: TransactionSource,
            walletId: String,
            databaseKey: ByteArray,
            fallbackHistoryBlockWindow: Long = DEFAULT_FALLBACK_HISTORY_BLOCK_WINDOW,
            scanHistoricalEip20: Boolean = true,
            eventListenerFactory: EventListener.Factory? = null,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ): EthereumKit {
            val seed = Mnemonic().toSeed(words, passphrase)
            val privateKey = Signer.privateKey(seed, chain)
            val address = ethereumAddress(privateKey)
            return getInstance(
                application,
                address,
                chain,
                rpcSource,
                transactionSource,
                walletId,
                databaseKey,
                fallbackHistoryBlockWindow,
                scanHistoricalEip20,
                eventListenerFactory,
                nameResolver
            )
        }

        /**
         * Opens the wallet's encrypted databases with [databaseKey] (exactly 32 bytes); call [migrateDatabase]
         * with the same key first. An invalid key or [walletId] throws [IllegalArgumentException] before any I/O.
         *
         * Recovery: [DatabaseMigrationRequiredException] or [DatabaseMigrationInProgressException] mean
         * [migrateDatabase] has to run; [DatabaseKeyMismatchException] keeps the files unchanged and only
         * [clear] plus a new key recovers, losing the stored wallet data.
         */
        suspend fun getInstance(
            application: PlatformContext,
            address: Address,
            chain: Chain,
            rpcSource: RpcSource,
            transactionSource: TransactionSource,
            walletId: String,
            databaseKey: ByteArray,
            fallbackHistoryBlockWindow: Long = DEFAULT_FALLBACK_HISTORY_BLOCK_WINDOW,
            scanHistoricalEip20: Boolean = true,
            eventListenerFactory: EventListener.Factory? = null,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ): EthereumKit {
            EthereumKitDatabases.requireValidDatabaseKey(databaseKey)
            EthereumKitDatabases.requireValidWalletId(walletId)
            val databases = EthereumDatabaseManager.open(application, chain, walletId, databaseKey, nameResolver)
            val storage = ApiStorage(databases.api)
            val erc20Storage = Eip20Storage(databases.erc20)
            // All reads happen before any listener is registered.
            val state = EthereumKitState()
            val lastScannedBlock = EthereumKitDatabases.readOrClose(databases::close) {
                state.lastBlockHeight = storage.getLastBlockHeight()
                state.accountState = storage.getAccountState()
                erc20Storage.getLastScannedBlock()
            }

            val connectionManager = ConnectionManager.getInstance(application)
            val log = kitLogger(chain.id)

            val syncer: IRpcSyncer = when (rpcSource) {
                is RpcSource.WebSocket -> {
                    val rpcWebSocket = NodeWebSocket(rpcSource.uri, gson, rpcSource.auth, eventListenerFactory, log)
                    val webSocketRpcSyncer = WebSocketRpcSyncer(rpcWebSocket, gson, log)

                    rpcWebSocket.listener = webSocketRpcSyncer

                    webSocketRpcSyncer
                }

                is RpcSource.Http -> {
                    val apiProvider = RpcApiProviderFactory.nodeApiProvider(rpcSource, eventListenerFactory, chain)
                    ApiRpcSyncer(apiProvider, connectionManager, chain.syncInterval)
                }
            }

            val transactionBuilder = TransactionBuilder(address, chain.id)
            val transactionProvider = transactionProvider(transactionSource, address, chain.id, eventListenerFactory)

            // Log scanning must stay on this kit's own chain: a foreign source writes foreign block
            // heights into the ERC-20 sync cursor. A WebSocket source has no HTTP endpoint to scan.
            val ownChainRpcSource = rpcSource as? RpcSource.Http

            val blockchain = RpcBlockchain.instance(address, storage, syncer, transactionBuilder, log)

            val transactionDatabase = databases.transactions
            val transactionStorage = TransactionStorage(transactionDatabase)
            val transactionSyncerStateStorage = TransactionSyncerStateStorage(transactionDatabase)
            val transactionSyncSourceStorage = TransactionSyncSourceStorage(transactionDatabase.transactionSyncSourceDao())

            val ethereumTransactionSyncer =
                EthereumTransactionSyncer(transactionProvider, transactionSyncerStateStorage, transactionSyncSourceStorage)
            val internalTransactionsSyncer =
                InternalTransactionSyncer(transactionProvider, transactionStorage)

            val accountDelegationState = AccountDelegationState()
            val decorationManager = DecorationManager(address, transactionStorage, accountDelegationState)
            decorationManager.addExtraDecorator(transactionSyncSourceStorage)
            val transactionManager = TransactionManager(
                address,
                transactionStorage,
                decorationManager,
                blockchain,
                transactionProvider
            )
            val transactionSyncManager = TransactionSyncManager(transactionManager, log)
            val explorerSyncScheduler = ExplorerSyncScheduler(chain)

            transactionSyncManager.add(internalTransactionsSyncer)
            transactionSyncManager.add(ethereumTransactionSyncer)

            val pendingTransactionSyncer = PendingTransactionSyncer(transactionStorage, blockchain, transactionManager, log)
            transactionSyncManager.add(pendingTransactionSyncer)
            transactionSyncManager.add(
                DelegationSyncer(transactionStorage, blockchain, transactionManager, accountDelegationState, address, chain.id, log)
            )
            val rawTransactionBroadcaster = RawTransactionBroadcaster(blockchain, transactionStorage, logger = log)
            val transactionRescanner = TransactionRescanner(
                blockchain,
                transactionProvider,
                transactionManager,
                transactionStorage,
                transactionSyncerStateStorage,
                erc20Storage
            )

            val nonceProvider = NonceProvider()
            nonceProvider.addProvider(blockchain)

            val ethereumKit = EthereumKit(
                blockchain,
                nonceProvider,
                transactionManager,
                transactionSyncManager,
                explorerSyncScheduler,
                connectionManager,
                address,
                chain,
                walletId,
                transactionProvider,
                ownChainRpcSource,
                fallbackHistoryBlockWindow,
                erc20Storage,
                decorationManager,
                scanHistoricalEip20,
                transactionSyncSourceStorage,
                rawTransactionBroadcaster,
                transactionRescanner,
                lastScannedBlock,
                state,
                eventListenerFactory,
                nameResolver
            )

            blockchain.listener = ethereumKit

            decorationManager.addTransactionDecorator(EthereumDecorator(address))

            return ethereumKit
        }

        /**
         * Encrypts the wallet's existing plaintext databases on [chain] with [databaseKey] (exactly 32 bytes),
         * keeping their data, and recovers an interrupted migration. Idempotent; call it before [getInstance]
         * with the same key. Arguments are checked like in [getInstance], before any I/O.
         *
         * Failures: [DatabaseKeyMismatchException] keeps the files unchanged, only [clear] plus a new key
         * recovers; [DatabaseMigrationConflictException] means another process migrates or clears, retry
         * later; [InsufficientDatabaseMigrationSpaceException] keeps the plaintext files, free space and retry.
         */
        suspend fun migrateDatabase(
            context: PlatformContext,
            chain: Chain,
            walletId: String,
            databaseKey: ByteArray,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ): DatabaseMigrationResult {
            EthereumKitDatabases.requireValidDatabaseKey(databaseKey)
            EthereumKitDatabases.requireValidWalletId(walletId)
            return EthereumDatabaseManager.migrate(context, chain, walletId, databaseKey, nameResolver)
        }

        /**
         * Deletes the wallet's databases on [chain] with any leftovers of an interrupted migration or clear.
         * Stop the kit first. Throws [IllegalArgumentException] for an invalid [walletId] before any I/O, and
         * [DatabaseMigrationConflictException] while another process migrates or clears; retry later.
         */
        suspend fun clear(
            context: PlatformContext,
            chain: Chain,
            walletId: String,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ) {
            EthereumKitDatabases.requireValidWalletId(walletId)
            EthereumDatabaseManager.clear(context, chain, walletId, nameResolver)
        }

        private fun transactionProvider(
            transactionSource: TransactionSource,
            address: Address,
            chainId: Int,
            eventListenerFactory: EventListener.Factory? = null
        ): ITransactionProvider {
            val sources = (listOf(transactionSource.type) + transactionSource.fallbacks).map { type ->
                when (type) {
                    is TransactionSource.SourceType.Etherscan -> {
                        val service = EtherscanService(
                            type.apiBaseUrl,
                            type.apiKeys,
                            chainId,
                            eventListenerFactory,
                            type.listPageSize
                        )
                        FallbackTransactionProvider.Source(service.host, EtherscanTransactionProvider(service, address))
                    }
                }
            }
            return FallbackTransactionProvider(sources, kitLogger(chainId))
        }

        private fun ethereumAddress(privateKey: BigInteger): Address {
            val publicKey =
                CryptoUtils.ecKeyFromPrivate(privateKey).publicKeyPoint.getEncoded(false).drop(1)
                    .toByteArray()
            return Address(CryptoUtils.sha3(publicKey).takeLast(20).toByteArray())
        }

    }

}
