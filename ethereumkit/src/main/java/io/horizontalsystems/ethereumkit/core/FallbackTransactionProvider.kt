package io.horizontalsystems.ethereumkit.core

import co.touchlab.kermit.Logger
import io.horizontalsystems.ethereumkit.network.EtherscanService
import io.horizontalsystems.ethereumkit.models.ProviderEip1155Transaction
import io.horizontalsystems.ethereumkit.models.ProviderEip721Transaction
import io.horizontalsystems.ethereumkit.models.ProviderInternalTransaction
import io.horizontalsystems.ethereumkit.models.ProviderTokenTransaction
import io.horizontalsystems.ethereumkit.models.ProviderTransaction
import io.reactivex.Single
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.onCompletion
import java.time.Instant

/**
 * Asks the configured explorers in their configured order, so a source that is out of credits or
 * down costs one failed call instead of the whole transaction history. Stateless per call: the
 * primary is tried again on every sync, so a recovered source is used again without a restart.
 */
class FallbackTransactionProvider(
    private val sources: List<Source>,
    private val log: Logger
) : ITransactionProvider {

    class Source(val host: String, val provider: ITransactionProvider)

    @Volatile
    private var lastSuccessfulHost: String? = null

    @Volatile
    private var lastError: String? = null

    private val orderedHosts = sources.joinToString(" -> ") { it.host }

    override val statusInfo: Map<String, Any>
        get() = buildMap {
            put("Transactions source", orderedHosts)
            lastSuccessfulHost?.let { put("Last history source", it) }
            lastError?.let { put("Last explorer error", it) }
        }

    override fun getTransactions(startBlock: Long): Single<List<ProviderTransaction>> =
        firstSuccessful { it.getTransactions(startBlock) }

    override fun getInternalTransactions(startBlock: Long): Single<List<ProviderInternalTransaction>> =
        firstSuccessful { it.getInternalTransactions(startBlock) }

    override fun getInternalTransactionsAsync(hash: ByteArray): Single<List<ProviderInternalTransaction>> =
        firstSuccessful { it.getInternalTransactionsAsync(hash) }

    override fun getTokenTransactions(startBlock: Long): Single<List<ProviderTokenTransaction>> =
        firstSuccessful { it.getTokenTransactions(startBlock) }

    override fun getEip721Transactions(startBlock: Long): Single<List<ProviderEip721Transaction>> =
        firstSuccessful { it.getEip721Transactions(startBlock) }

    override fun getEip1155Transactions(startBlock: Long): Single<List<ProviderEip1155Transaction>> =
        firstSuccessful { it.getEip1155Transactions(startBlock) }

    override fun getTransactionPages(startBlock: Long, endBlock: Long, requiredHash: ByteArray?): Flow<List<ProviderTransaction>> =
        firstSuccessfulWalk { it.getTransactionPages(startBlock, endBlock, requiredHash) }

    override fun getInternalTransactionPages(startBlock: Long, endBlock: Long, requiredHash: ByteArray?): Flow<List<ProviderInternalTransaction>> =
        firstSuccessfulWalk { it.getInternalTransactionPages(startBlock, endBlock, requiredHash) }

    override fun getTokenTransactionPages(startBlock: Long, endBlock: Long, requiredHash: ByteArray?): Flow<List<ProviderTokenTransaction>> =
        firstSuccessfulWalk { it.getTokenTransactionPages(startBlock, endBlock, requiredHash) }

    /**
     * The next source walks the list from the start, so pages of explorers with different coverage are never joined.
     * `catch` sees only the walk itself: a collector that fails to store a page does not blame the explorer.
     */
    private fun <T> firstSuccessfulWalk(walk: (ITransactionProvider) -> Flow<T>): Flow<T> =
        sources.indices.drop(1)
            .fold(attemptWalk(sources.first(), walk)) { chain, index ->
                chain.catch { error ->
                    logSwitch(index, error)
                    emitAll(attemptWalk(sources[index], walk))
                }
            }
            .catch { error ->
                logAllFailed(error)
                throw error
            }

    private fun <T> attemptWalk(source: Source, walk: (ITransactionProvider) -> Flow<T>): Flow<T> =
        walk(source.provider)
            .onCompletion { error -> if (error == null) lastSuccessfulHost = source.host }
            .catch { error ->
                recordFailure(source, error)
                throw error
            }

    private fun <T> firstSuccessful(call: (ITransactionProvider) -> Single<T>): Single<T> =
        sources.indices.drop(1)
            .fold(attempt(sources.first(), call)) { chain, index ->
                chain.onErrorResumeNext { error: Throwable ->
                    logSwitch(index, error)
                    attempt(sources[index], call)
                }
            }
            .doOnError(::logAllFailed)

    private fun <T> attempt(source: Source, call: (ITransactionProvider) -> Single<T>): Single<T> =
        call(source.provider)
            .doOnSuccess { lastSuccessfulHost = source.host }
            .doOnError { recordFailure(source, it) }

    private fun logSwitch(index: Int, error: Throwable) =
        log.w { "${sources[index - 1].host} failed (${error.describe()}), switching to ${sources[index].host}" }

    private fun logAllFailed(error: Throwable) =
        log.w { "all transaction sources failed (${error.describe()})" }

    private fun recordFailure(source: Source, error: Throwable) {
        lastError = "${Instant.now()} ${source.host} ${error.describe()}"
    }

    // Only the error class, except the key-free refusal text of InvalidApiKey: any other message
    // (OkHttp, ResponseError) can carry the full URL, and that carries the API key.
    private fun Throwable.describe(): String {
        val refusal = (this as? EtherscanService.RequestError.InvalidApiKey)?.message
        return if (refusal.isNullOrBlank()) javaClass.simpleName else "${javaClass.simpleName}: ${refusal.take(MAX_REFUSAL_LENGTH)}"
    }

    private companion object {
        const val MAX_REFUSAL_LENGTH = 160
    }
}
