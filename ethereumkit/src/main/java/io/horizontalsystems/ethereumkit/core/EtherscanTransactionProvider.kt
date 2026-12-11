package io.horizontalsystems.ethereumkit.core

import co.touchlab.kermit.Logger
import io.horizontalsystems.ethereumkit.api.models.EtherscanResponse
import io.horizontalsystems.ethereumkit.models.*
import io.horizontalsystems.ethereumkit.network.EtherscanService
import io.reactivex.Single
import io.reactivex.schedulers.Schedulers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.rx2.await

class EtherscanTransactionProvider(
    private val etherscanService: EtherscanService,
    private val address: Address
) : ITransactionProvider {

    private val log = Logger.withTag("EtherscanTransactionProvider")

    override fun getTransactions(startBlock: Long): Single<List<ProviderTransaction>> {
        return etherscanService.getTransactionList(address, startBlock)
            .map { response -> response.result.distinctBy { it["hash"] }.readable(::transaction) }
    }

    override fun getInternalTransactions(startBlock: Long): Single<List<ProviderInternalTransaction>> {
        return etherscanService.getInternalTransactionList(address, startBlock)
            .map { response ->
                response.result.readable { internalTransaction(it, it.getHashOrTransactionHash().hexStringToByteArray()) }
            }
    }

    override fun getInternalTransactionsAsync(hash: ByteArray): Single<List<ProviderInternalTransaction>> {
        return etherscanService.getInternalTransactionsAsync(hash)
            .map { response -> response.result.readable { internalTransaction(it, hash) } }
    }

    override fun getTokenTransactions(startBlock: Long): Single<List<ProviderTokenTransaction>> {
        return etherscanService.getTokenTransactions(address, startBlock)
            .map { response -> response.result.readable(::tokenTransaction) }
    }

    override fun getTransactionPages(startBlock: Long, endBlock: Long, requiredHash: ByteArray?): Flow<List<ProviderTransaction>> =
        pages(
            startBlock, endBlock, requiredHash,
            request = { lastBlock -> etherscanService.getTransactionList(address, startBlock, lastBlock) },
            read = { transaction(it.fields) }
        )

    override fun getInternalTransactionPages(startBlock: Long, endBlock: Long, requiredHash: ByteArray?): Flow<List<ProviderInternalTransaction>> =
        pages(
            startBlock, endBlock, requiredHash,
            request = { lastBlock -> etherscanService.getInternalTransactionList(address, startBlock, lastBlock, sort = "desc") },
            read = { row -> if (row.fields["to"].isNullOrEmpty()) null else internalTransaction(row.fields, row.hash) }
        )

    override fun getTokenTransactionPages(startBlock: Long, endBlock: Long, requiredHash: ByteArray?): Flow<List<ProviderTokenTransaction>> =
        pages(
            startBlock, endBlock, requiredHash,
            request = { lastBlock -> etherscanService.getTokenTransactions(address, startBlock, lastBlock) },
            read = { tokenTransaction(it.fields) }
        )

    /** [read] returns null for a row that is fine but has nothing to store, and throws for an unreadable one. */
    private fun <T : Any> pages(
        startBlock: Long,
        endBlock: Long,
        requiredHash: ByteArray?,
        request: (lastBlock: Long) -> Single<EtherscanResponse>,
        read: (ExplorerRow) -> T?
    ): Flow<List<T>> = flow {
        var lastBlock = endBlock

        while (lastBlock >= startBlock) {
            val rows = request(lastBlock).subscribeOn(Schedulers.io()).await().result
                .map { ExplorerRow(it, it.getHashOrTransactionHash().strictHexToByteArray()) }
            val requestedRows = rows.filter { it.blockNumber == null || it.blockNumber in startBlock..lastBlock }

            if (rows.size < etherscanService.listPageSize) {
                emit(readPage(requestedRows, requiredHash, read))
                return@flow
            }

            val blocks = requestedRows.mapNotNull { it.blockNumber }
            val oldestBlock = blocks.minOrNull()
                ?: throw EtherscanService.RequestError.ResponseError("Full page without the requested blocks")
            lastBlock = if (blocks.all { it == oldestBlock }) {
                skipOversizedBlock(oldestBlock, requiredHash)
                oldestBlock - 1
            } else {
                // The page may end in the middle of its oldest block, so the next one starts with that block again.
                emit(readPage(requestedRows.filter { it.blockNumber != oldestBlock }, requiredHash, read))
                oldestBlock
            }
        }
    }

    private fun skipOversizedBlock(blockNumber: Long, requiredHash: ByteArray?) {
        if (requiredHash != null) {
            throw EtherscanService.RequestError.ResponseError("Block $blockNumber does not fit in one page")
        }
        log.w { "block $blockNumber skipped: it does not fit in one page of ${etherscanService.host}" }
    }

    private fun <T : Any> readPage(rows: List<ExplorerRow>, requiredHash: ByteArray?, read: (ExplorerRow) -> T?): List<T> {
        val unreadableHashes = mutableSetOf<String>()
        val items = rows.mapNotNull { row ->
            try {
                read(row)?.let { row.hashString to it }
            } catch (error: Throwable) {
                unreadableHashes.add(row.hashString)
                null
            }
        }

        if (unreadableHashes.isNotEmpty()) {
            if (requiredHash.toHexString() in unreadableHashes) {
                throw EtherscanService.RequestError.ResponseError("Unreadable row of the requested transaction")
            }
            log.w { "unreadable rows of ${etherscanService.host}, transactions left as they are: $unreadableHashes" }
        }
        return items.filter { (hash, _) -> hash !in unreadableHashes }.map { (_, item) -> item }
    }

    private class ExplorerRow(val fields: Map<String, String>, val hash: ByteArray) {
        val hashString: String = hash.toHexString()
        val blockNumber: Long? = fields["blockNumber"]?.toLongOrNull()

        init {
            require(hash.size == HASH_SIZE) { "Invalid transaction hash" }
        }
    }

    private companion object {
        const val HASH_SIZE = 32
    }

    private fun <T : Any> List<Map<String, String>>.readable(read: (Map<String, String>) -> T): List<T> = mapNotNull {
        try {
            read(it)
        } catch (throwable: Throwable) {
            null
        }
    }

    private fun transaction(tx: Map<String, String>): ProviderTransaction {
        val blockNumber = tx.getValue("blockNumber").toLong()
        val timestamp = tx.getValue("timeStamp").toLong()
        val hash = tx.getValue("hash").hexStringToByteArray()
        val nonce = tx.getValue("nonce").toLong()
        val blockHash = tx["blockHash"]?.hexStringToByteArray()
        val transactionIndex = tx.getValue("transactionIndex").toInt()
        val from = Address(tx.getValue("from"))
        val to = getAddressOrNull(tx["to"])
        val value = tx.getValue("value").toBigInteger()
        val gasLimit = tx.getValue("gas").toLong()
        val gasPrice = tx.getValue("gasPrice").toLong()
        val isError = tx["isError"]?.toIntOrNull()
        val txReceiptStatus = tx["txreceipt_status"]?.toIntOrNull()
        val input = tx.getValue("input").hexStringToByteArray()
        val cumulativeGasUsed = tx["cumulativeGasUsed"]?.toLongOrNull()
        val gasUsed = tx["gasUsed"]?.toLongOrNull()

        return ProviderTransaction(
            blockNumber, timestamp, hash, nonce, blockHash, transactionIndex, from, to, value, gasLimit, gasPrice,
            isError, txReceiptStatus, input, cumulativeGasUsed, gasUsed
        )
    }

    private fun internalTransaction(internalTx: Map<String, String>, hash: ByteArray): ProviderInternalTransaction {
        val blockNumber = internalTx.getValue("blockNumber").toLong()
        val timestamp = internalTx.getValue("timeStamp").toLong()
        val from = Address(internalTx.getValue("from"))
        val to = Address(internalTx.getValue("to"))
        val value = internalTx.getValue("value").toBigInteger()
        val traceId = internalTx.getTraceId()

        return ProviderInternalTransaction(hash, blockNumber, timestamp, from, to, value, traceId)
    }

    private fun tokenTransaction(tx: Map<String, String>): ProviderTokenTransaction {
        val blockNumber = tx.getValue("blockNumber").toLong()
        val timestamp = tx.getValue("timeStamp").toLong()
        val hash = tx.getValue("hash").hexStringToByteArray()
        val nonce = tx.getValue("nonce").toLong()
        val blockHash = tx.getValue("blockHash").hexStringToByteArray()
        val from = Address(tx.getValue("from"))
        val contractAddress = Address(tx.getValue("contractAddress"))
        val to = Address(tx.getValue("to"))
        val value = tx.getValue("value").toBigInteger()
        val tokenName = tx.getValue("tokenName")
        val tokenSymbol = tx.getValue("tokenSymbol")
        val tokenDecimal = tx.getValue("tokenDecimal").toInt()
        val transactionIndex = tx.getValue("transactionIndex").toInt()
        val gasLimit = tx.getValue("gas").toLong()
        val gasPrice = tx.getValue("gasPrice").toLong()
        val gasUsed = tx.getValue("gasUsed").toLong()
        val cumulativeGasUsed = tx.getValue("cumulativeGasUsed").toLong()

        return ProviderTokenTransaction(
            blockNumber = blockNumber,
            timestamp = timestamp,
            hash = hash,
            nonce = nonce,
            blockHash = blockHash,
            from = from,
            contractAddress = contractAddress,
            to = to,
            value = value,
            tokenName = tokenName,
            tokenSymbol = tokenSymbol,
            tokenDecimal = tokenDecimal,
            transactionIndex = transactionIndex,
            gasLimit = gasLimit,
            gasPrice = gasPrice,
            gasUsed = gasUsed,
            cumulativeGasUsed = cumulativeGasUsed,
            input = null
        )
    }

    override fun getEip721Transactions(startBlock: Long): Single<List<ProviderEip721Transaction>> {
        return etherscanService.getEip721Transactions(address, startBlock)
            .map { response ->
                response.result.mapNotNull { tx ->
                    try {
                        val blockNumber = tx.getValue("blockNumber").toLong()
                        val timestamp = tx.getValue("timeStamp").toLong()
                        val hash = tx.getValue("hash").hexStringToByteArray()
                        val nonce = tx.getValue("nonce").toLong()
                        val blockHash = tx.getValue("blockHash").hexStringToByteArray()
                        val from = Address(tx.getValue("from"))
                        val contractAddress = Address(tx.getValue("contractAddress"))
                        val to = Address(tx.getValue("to"))
                        val tokenId = tx.getValue("tokenID").toBigInteger()
                        val tokenName = tx.getValue("tokenName")
                        val tokenSymbol = tx.getValue("tokenSymbol")
                        val tokenDecimal = tx.getValue("tokenDecimal").toInt()
                        val transactionIndex = tx.getValue("transactionIndex").toInt()
                        val gasLimit = tx.getValue("gas").toLong()
                        val gasPrice = tx.getValue("gasPrice").toLong()
                        val gasUsed = tx.getValue("gasUsed").toLong()
                        val cumulativeGasUsed = tx.getValue("cumulativeGasUsed").toLong()

                        ProviderEip721Transaction(
                            blockNumber = blockNumber,
                            timestamp = timestamp,
                            hash = hash,
                            nonce = nonce,
                            blockHash = blockHash,
                            transactionIndex = transactionIndex,
                            gasLimit = gasLimit,
                            gasPrice = gasPrice,
                            gasUsed = gasUsed,
                            cumulativeGasUsed = cumulativeGasUsed,
                            contractAddress = contractAddress,
                            from = from,
                            to = to,
                            tokenId = tokenId,
                            tokenName = tokenName,
                            tokenSymbol = tokenSymbol,
                            tokenDecimal = tokenDecimal
                        )
                    } catch (throwable: Throwable) {
                        null
                    }
                }
            }
    }

    override fun getEip1155Transactions(startBlock: Long): Single<List<ProviderEip1155Transaction>> {
        return etherscanService.getEip1155Transactions(address, startBlock)
            .map { response ->
                response.result.mapNotNull { tx ->
                    try {
                        val blockNumber = tx.getValue("blockNumber").toLong()
                        val timestamp = tx.getValue("timeStamp").toLong()
                        val hash = tx.getValue("hash").hexStringToByteArray()
                        val nonce = tx.getValue("nonce").toLong()
                        val blockHash = tx.getValue("blockHash").hexStringToByteArray()
                        val from = Address(tx.getValue("from"))
                        val contractAddress = Address(tx.getValue("contractAddress"))
                        val to = Address(tx.getValue("to"))

                        val tokenId = tx.getValue("tokenID").toBigInteger()
                        val tokenValue = tx.getValue("tokenValue").toInt()
                        val tokenName = tx.getValue("tokenName")
                        val tokenSymbol = tx.getValue("tokenSymbol")
                        val transactionIndex = tx.getValue("transactionIndex").toInt()
                        val gasLimit = tx.getValue("gas").toLong()
                        val gasPrice = tx.getValue("gasPrice").toLong()
                        val gasUsed = tx.getValue("gasUsed").toLong()
                        val cumulativeGasUsed = tx.getValue("cumulativeGasUsed").toLong()

                        ProviderEip1155Transaction(
                            blockNumber = blockNumber,
                            timestamp = timestamp,
                            hash = hash,
                            nonce = nonce,
                            blockHash = blockHash,
                            transactionIndex = transactionIndex,
                            gasLimit = gasLimit,
                            gasPrice = gasPrice,
                            gasUsed = gasUsed,
                            cumulativeGasUsed = cumulativeGasUsed,
                            contractAddress = contractAddress,
                            from = from,
                            to = to,
                            tokenId = tokenId,
                            tokenValue = tokenValue,
                            tokenName = tokenName,
                            tokenSymbol = tokenSymbol
                        )
                    } catch (throwable: Throwable) {
                        null
                    }
                }
            }

    }

    private fun getAddressOrNull(addressString: String?): Address? =
        if (!addressString.isNullOrEmpty()) Address(addressString) else null

    // Blockscout names an internal transaction's parent hash/trace differently from Etherscan.
    private fun Map<String, String>.getHashOrTransactionHash(): String = this["hash"] ?: getValue("transactionHash")
    private fun Map<String, String>.getTraceId(): String = this["traceId"] ?: getValue("index")

}
