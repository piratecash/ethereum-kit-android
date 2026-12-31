package io.horizontalsystems.erc20kit.core

import io.horizontalsystems.databasenaming.DatabaseNameResolver
import io.horizontalsystems.erc20kit.contract.Eip20ContractMethodFactories
import io.horizontalsystems.ethereumkit.PlatformContext
import io.horizontalsystems.ethereumkit.core.EthereumKit
import io.horizontalsystems.ethereumkit.core.EthereumKit.SyncState
import io.horizontalsystems.ethereumkit.core.RpcLogsTokenTransactionProvider
import io.horizontalsystems.ethereumkit.core.kitLogger
import io.horizontalsystems.ethereumkit.database.EthereumKitDatabases
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.Chain
import io.horizontalsystems.ethereumkit.models.DefaultBlockParameter
import io.horizontalsystems.ethereumkit.models.FullTransaction
import io.horizontalsystems.ethereumkit.models.TransactionData
import io.horizontalsystems.sqlcipher.room.DatabaseMigrationResult
import io.reactivex.BackpressureStrategy
import io.reactivex.Flowable
import io.reactivex.Single
import io.reactivex.disposables.CompositeDisposable
import io.reactivex.schedulers.Schedulers
import java.math.BigInteger
import io.horizontalsystems.ethereumkit.models.RpcSource

class Erc20Kit(
    private val ethereumKit: EthereumKit,
    private val transactionManager: TransactionManager,
    private val balanceManager: IBalanceManager,
    private val allowanceManager: AllowanceManager,
    private val state: KitState = KitState()
) : IBalanceManagerListener {

    private val disposables = CompositeDisposable()

    init {
        onSyncStateUpdate(ethereumKit.syncState)
        state.balance = balanceManager.balance

        ethereumKit.syncStateFlowable
            .subscribe {
                onSyncStateUpdate(it)
            }.let {
                disposables.add(it)
            }

        transactionManager.transactionsAsync
            .subscribeOn(Schedulers.io())
            .subscribe {
                // A response arriving after pauseNetwork() must not put the kit back on the network.
                if (ethereumKit.isStarted) {
                    balanceManager.sync()
                }
            }.let {
                disposables.add(it)
            }

        ethereumKit.accountStatePollFlowable
            .subscribeOn(Schedulers.io())
            .subscribe {
                if (ethereumKit.isStarted) {
                    balanceManager.sync()
                }
            }.let {
                disposables.add(it)
            }
    }

    val syncState: SyncState
        get() = state.syncState

    val syncStateFlowable: Flowable<SyncState>
        get() = state.syncStateSubject.toFlowable(BackpressureStrategy.LATEST)

    val transactionsSyncState: SyncState
        get() = ethereumKit.transactionsSyncState

    val transactionsSyncStateFlowable: Flowable<SyncState>
        get() = ethereumKit.transactionsSyncStateFlowable

    val balance: BigInteger?
        get() = state.balance

    val balanceFlowable: Flowable<BigInteger>
        get() = state.balanceSubject.toFlowable(BackpressureStrategy.LATEST)

    val transactionsFlowable: Flowable<List<FullTransaction>>
        get() = transactionManager.transactionsAsync

    fun start() {
        balanceManager.sync()
    }

    fun stop() {
        transactionManager.stop()

        disposables.clear()
    }

    fun refresh() {}

    fun getAllowanceAsync(
        spenderAddress: Address,
        defaultBlockParameter: DefaultBlockParameter = DefaultBlockParameter.Latest
    ): Single<BigInteger> {
        return allowanceManager.allowance(spenderAddress, defaultBlockParameter)
    }

    fun buildApproveTransactionData(spenderAddress: Address, amount: BigInteger): TransactionData {
        return allowanceManager.approveTransactionData(spenderAddress, amount)
    }

    fun buildTransferTransactionData(to: Address, value: BigInteger): TransactionData {
        return transactionManager.buildTransferTransactionData(to, value)
    }

    fun getTransactionsAsync(fromHash: ByteArray?, limit: Int?): Single<List<FullTransaction>> {
        return transactionManager.getTransactionsAsync(fromHash, limit)
    }

    suspend fun getPendingTransactions(): List<FullTransaction> {
        return transactionManager.getPendingTransactions()
    }

    //region IBalanceManagerListener
    override fun onSyncBalanceSuccess(balance: BigInteger) {
        val changed = state.balance != balance
        state.balance = balance
        state.syncState = SyncState.Synced()

        // A token balance can only change through a transaction the history does not have yet.
        if (changed) ethereumKit.onTokenBalanceChanged()
    }

    override fun onSyncBalanceError(error: Throwable) {
        state.syncState = SyncState.NotSynced(error)
    }
    //endregion

    private fun onSyncStateUpdate(syncState: SyncState) {
        when (syncState) {
            is SyncState.NotSynced -> state.syncState = SyncState.NotSynced(syncState.error)
            is SyncState.Syncing -> state.syncState = SyncState.Syncing()
            is SyncState.Synced -> {
                // A Synced emitted just before the parent kit paused must not request the balance.
                if (!ethereumKit.isStarted) return

                state.syncState = SyncState.Syncing()
                balanceManager.sync()
            }
        }
    }

    companion object {

        /**
         * Opens the token database with [databaseKey] (exactly 32 bytes, invalid → [IllegalArgumentException]
         * before any I/O); run [migrateDatabases] with the same key first. Failures as in [EthereumKit.getInstance].
         */
        suspend fun getInstance(
            context: PlatformContext,
            ethereumKit: EthereumKit,
            contractAddress: Address,
            databaseKey: ByteArray
        ): Erc20Kit {
            EthereumKitDatabases.requireValidDatabaseKey(databaseKey)

            val address = ethereumKit.receiveAddress

            val erc20KitDatabase = Erc20DatabaseManager.open(
                context,
                ethereumKit.chain,
                ethereumKit.walletId,
                contractAddress,
                databaseKey,
                ethereumKit.nameResolver
            )
            val roomStorage = Erc20Storage(erc20KitDatabase)
            val balanceStorage: ITokenBalanceStorage = roomStorage
            val storedBalance = EthereumKitDatabases.readOrClose({ EthereumKitDatabases.close(erc20KitDatabase) }) { balanceStorage.getBalance() }

            val dataProvider: IDataProvider = DataProvider(ethereumKit)
            val transactionManager = TransactionManager(contractAddress, ethereumKit)
            val balanceManager: IBalanceManager =
                BalanceManager(contractAddress, address, balanceStorage, dataProvider, storedBalance)
            val allowanceManager = AllowanceManager(ethereumKit, contractAddress, address)

            val erc20Kit =
                Erc20Kit(ethereumKit, transactionManager, balanceManager, allowanceManager)

            balanceManager.listener = erc20Kit

            return erc20Kit
        }

        fun addTransactionSyncer(ethereumKit: EthereumKit) {
            val transactionSaver = TransactionSaver(ethereumKit.eip20Storage)
            val ownChainRpcSource = ethereumKit.ownChainRpcSource
            val historicalRpcSource = ownChainRpcSource?.takeIf { ethereumKit.scanHistoricalEip20 }

            ethereumKit.addTransactionSyncer(
                transactionSyncer = Erc20TransactionSyncer(
                    transactionProvider = ethereumKit.transactionProvider,
                    tokenTransactionProvider = ownChainRpcSource?.let { rpcLogsProvider(ethereumKit, it) },
                    fallbackHistoryBlockWindow = ethereumKit.fallbackHistoryBlockWindow,
                    storage = ethereumKit.eip20Storage,
                    transactionSaver = transactionSaver,
                    syncSourceStorage = ethereumKit.transactionSyncSourceStorage,
                    chainHeadProvider = ethereumKit,
                    transactionManager = ethereumKit.transactionManager,
                    scanListener = ethereumKit,
                    log = kitLogger(ethereumKit.chain.id)
                )
            )

            ownChainRpcSource?.let {
                ethereumKit.addTransactionSyncer(
                    RecentErc20TransfersSyncer(
                        // Own instance: the provider's caches are not thread-safe
                        tokenTransactionProvider = rpcLogsProvider(ethereumKit, it),
                        transactionManager = ethereumKit.transactionManager,
                        transactionSaver = transactionSaver,
                        syncSourceStorage = ethereumKit.transactionSyncSourceStorage,
                        storage = ethereumKit.eip20Storage,
                        awaitExplorerHistory = historicalRpcSource != null,
                        log = kitLogger(ethereumKit.chain.id)
                    )
                )
            }

            if (historicalRpcSource != null) {
                val historicalSyncer = HistoricalErc20Syncer(
                    transactionManager = ethereumKit.transactionManager,
                    // Separate instance to avoid shared mutable state (caches)
                    tokenTransactionProvider = rpcLogsProvider(ethereumKit, historicalRpcSource),
                    storage = ethereumKit.eip20Storage,
                    transactionSaver = transactionSaver,
                    connectionManager = ethereumKit.connectionManager,
                    logger = kitLogger(ethereumKit.chain.id)
                )
                ethereumKit.setHistoricalSyncer(historicalSyncer)
            }
        }

        private fun rpcLogsProvider(ethereumKit: EthereumKit, rpcSource: RpcSource.Http) =
            RpcLogsTokenTransactionProvider(
                uris = rpcSource.uris,
                address = ethereumKit.receiveAddress,
                chainId = ethereumKit.chain.id,
                eventListenerFactory = ethereumKit.eventListenerFactory,
                auth = rpcSource.auth
            )

        fun addDecorators(ethereumKit: EthereumKit) {
            ethereumKit.addMethodDecorator(Eip20MethodDecorator(Eip20ContractMethodFactories))
            ethereumKit.addEventDecorator(
                Eip20EventDecorator(
                    ethereumKit.receiveAddress,
                    ethereumKit.eip20Storage,
                    kitLogger(ethereumKit.chain.id)
                )
            )
            ethereumKit.addTransactionDecorator(Eip20TransactionDecorator(ethereumKit.receiveAddress))
        }

        /**
         * Encrypts every token database of [walletId] on [chain] with [databaseKey], keeping the data; same
         * contract and failures as [EthereumKit.migrateDatabase]. Under a [nameResolver] other than
         * [DatabaseNameResolver.Identity] only [contractAddresses] are migrated; interrupted work is recovered either way.
         */
        suspend fun migrateDatabases(
            context: PlatformContext,
            chain: Chain,
            walletId: String,
            databaseKey: ByteArray,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
            contractAddresses: Collection<Address> = emptyList(),
        ): DatabaseMigrationResult {
            EthereumKitDatabases.requireValidDatabaseKey(databaseKey)
            EthereumKitDatabases.requireValidWalletId(walletId)
            return Erc20DatabaseManager.migrate(context, chain, walletId, databaseKey, nameResolver, contractAddresses)
        }

        /**
         * Deletes every token database of [walletId] on [chain]; same contract as [EthereumKit.clear].
         * Under a [nameResolver] other than [DatabaseNameResolver.Identity] only [contractAddresses] are deleted.
         */
        suspend fun clear(
            context: PlatformContext,
            chain: Chain,
            walletId: String,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
            contractAddresses: Collection<Address> = emptyList(),
        ) {
            EthereumKitDatabases.requireValidWalletId(walletId)
            Erc20DatabaseManager.clear(context, chain, walletId, nameResolver, contractAddresses)
        }
    }

}
