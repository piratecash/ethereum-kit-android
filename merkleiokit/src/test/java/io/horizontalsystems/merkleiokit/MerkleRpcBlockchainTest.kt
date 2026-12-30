package io.horizontalsystems.merkleiokit

import co.touchlab.kermit.Logger
import io.horizontalsystems.ethereumkit.api.core.ApiRpcSyncer
import io.horizontalsystems.ethereumkit.api.core.NodeApiProvider
import io.horizontalsystems.ethereumkit.api.jsonrpc.JsonRpc.ResponseError.RpcError
import io.horizontalsystems.ethereumkit.core.EthereumKit
import io.horizontalsystems.ethereumkit.core.EthereumKit.BroadcastUnconfirmed
import io.horizontalsystems.ethereumkit.core.TransactionBuilder
import io.horizontalsystems.ethereumkit.core.toHexString
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.GasPrice
import io.horizontalsystems.ethereumkit.models.RawTransaction
import io.horizontalsystems.ethereumkit.models.Signature
import io.mockk.coVerify
import io.mockk.mockk
import io.reactivex.plugins.RxJavaPlugins
import io.reactivex.schedulers.Schedulers
import io.reactivex.schedulers.TestScheduler
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigInteger
import java.net.URI
import java.util.concurrent.TimeUnit

class MerkleRpcBlockchainTest {
    private val address = Address("0x3535353535353535353535353535353535353535")
    private val hashManager = mockk<MerkleTransactionHashManager>(relaxed = true)
    private val server = MockWebServer()
    private val clock = TestScheduler()

    private val rawTransaction = RawTransaction(
        gasPrice = GasPrice.Legacy(1),
        gasLimit = 21_000,
        to = address,
        value = BigInteger.ONE,
        nonce = 0,
    )
    private val signature = Signature(v = 27, r = ByteArray(32) { 1 }, s = ByteArray(32) { 2 })

    @Before
    fun setUp() {
        EthereumKit.init()
        Logger.setLogWriters(emptyList())
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        RxJavaPlugins.setComputationSchedulerHandler { clock }
    }

    @After
    fun tearDown() {
        RxJavaPlugins.reset()
        server.shutdown()
    }

    @Test
    fun send_connectionDroppedAndTxMissing_failsUnconfirmedWithoutSavingHash() {
        merkleAnswers(broadcast = DROPPED, lookup = MISSING)

        val error = send().errors().single() as BroadcastUnconfirmed

        assertArrayEquals(transactionHash(), error.transactionHash)
        coVerify(exactly = 0) { hashManager.save(any()) }
    }

    @Test
    fun send_connectionDroppedButMerkleHasTx_savesHash() {
        merkleAnswers(broadcast = DROPPED, lookup = found())

        send().assertValueCount(1)

        coVerify(exactly = 1) { hashManager.save(match { it.hash.contentEquals(transactionHash()) }) }
    }

    @Test
    fun send_refusedAndTxMissing_failsWithRefusal() {
        merkleAnswers(broadcast = REFUSED, lookup = MISSING)

        val error = send().errors().single()

        assertTrue(error is RpcError)
        coVerify(exactly = 0) { hashManager.save(any()) }
    }

    private fun send() = blockchain().send(rawTransaction, signature, "tag").test().also { observer ->
        if (!observer.isTerminated) clock.advanceTimeBy(15, TimeUnit.SECONDS)
    }

    private fun blockchain(): MerkleRpcBlockchain {
        val provider = NodeApiProvider(
            listOf(URI("http://127.0.0.1:${server.port}")), EthereumKit.gson, logger = Logger.withTag("Test")
        )
        return MerkleRpcBlockchain(
            address, hashManager, ApiRpcSyncer(provider, mockk(relaxed = true), 15), TransactionBuilder(address, 1)
        )
    }

    private fun transactionHash() = TransactionBuilder(address, 1).transaction(rawTransaction, signature).hash

    private fun merkleAnswers(broadcast: MockResponse, lookup: MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if ("eth_sendRawTransaction" in request.body.readUtf8()) broadcast else lookup
        }
    }

    private fun found() = MockResponse().setBody(
        """{"jsonrpc":"2.0","id":1,"result":{"hash":"${transactionHash().toHexString()}","nonce":"0x0","from":"${address.hex}",
           "to":"${address.hex}","value":"0x1","gasPrice":"0x1","gas":"0x5208","input":"0x"}}"""
    )

    companion object {
        private val DROPPED = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        private val MISSING = MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"result":null}""")
        private val REFUSED =
            MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"nonce too low"}}""")
    }
}
