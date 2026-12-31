package io.horizontalsystems.uniswapkit.v3

import io.horizontalsystems.ethereumkit.contracts.ContractMethod
import io.horizontalsystems.ethereumkit.crypto.InternalBouncyCastleProvider
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.uniswapkit.decorations.SwapDecoration
import io.horizontalsystems.uniswapkit.v3.contract.UniswapV3ContractMethodFactories
import io.horizontalsystems.uniswapkit.v3.router.ExactInputMethod
import io.horizontalsystems.uniswapkit.v3.router.ExactInputSingleMethod
import io.horizontalsystems.uniswapkit.v3.router.ExactOutputMethod
import io.horizontalsystems.uniswapkit.v3.router.ExactOutputSingleMethod
import io.horizontalsystems.uniswapkit.v3.router.MulticallMethod
import io.horizontalsystems.uniswapkit.v3.router.RefundETHMethod
import io.horizontalsystems.uniswapkit.v3.router.SwapRouter
import io.horizontalsystems.uniswapkit.v3.router.UnwrapWETH9Method
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigInteger
import java.security.Security

class UniswapV3TransactionDecoratorTest {

    @Test
    fun decoration_multicallIsNotOneSwapWithItsPayout_returnsNull() {
        val sell = exactInputSingle(tokenOut = weth, recipient = router)
        val cases = mapOf(
            "two swaps" to listOf(sell, sell),
            "swap after unwrap" to listOf(sell, unwrap, sell),
            "unwrap first" to listOf(unwrap, sell),
            "refund first" to listOf(RefundETHMethod(), sell),
            "two unwraps" to listOf(sell, unwrap, unwrap),
            "two refunds" to listOf(sell, RefundETHMethod(), RefundETHMethod()),
            "no swap" to listOf(unwrap),
        )

        cases.forEach { (name, methods) -> assertNull(name, decorate(methods)) }
    }

    @Test
    fun decoration_unwrapDoesNotPayOutTheSwap_returnsNull() {
        val cases = mapOf(
            "another token bought" to exactInputSingle(tokenOut = otherToken, recipient = router),
            "paid to a stranger" to exactInputSingle(tokenOut = weth, recipient = stranger),
            "paid to the sender" to exactInputSingle(tokenOut = weth, recipient = SwapRouter.MSG_SENDER),
        )

        cases.forEach { (name, swap) -> assertNull(name, decorate(listOf(swap, unwrap))) }
    }

    @Test
    fun decoration_unwrapPaysOutTheSwap_showsUnwrapRecipient() {
        listOf(router, SwapRouter.ADDRESS_THIS).forEach { swapRecipient ->
            val swap = exactInputSingle(tokenOut = weth, recipient = swapRecipient)

            listOf(listOf(swap, unwrap), listOf(swap, RefundETHMethod(), unwrap)).forEach { methods ->
                val decoration = requireNotNull(decorate(methods))

                assertEquals(SwapDecoration.Token.EvmCoin, decoration.tokenOut)
                assertEquals(stranger, decoration.recipient)
            }
        }
    }

    @Test
    fun decoration_directSwap_showsAddressTheRouterPays() {
        val cases = mapOf(
            SwapRouter.MSG_SENDER to null,
            sender to null,
            SwapRouter.ADDRESS_THIS to router,
            stranger to stranger,
        )

        cases.forEach { (encoded, shown) ->
            val decoration = requireNotNull(decorate(listOf(exactInputSingle(recipient = encoded))))
            assertEquals(shown, decoration.recipient)
        }
    }

    @Test
    fun decoration_reservedRecipientOnUnknownContract_isLiteral() {
        listOf(SwapRouter.MSG_SENDER, SwapRouter.ADDRESS_THIS).forEach { recipient ->
            val swap = exactInputSingle(tokenOut = weth, recipient = recipient)

            assertEquals(recipient, decorate(listOf(swap), to = stranger)?.recipient)
            assertNull(decorate(listOf(swap, unwrap), to = stranger))
        }
    }

    @Test
    fun decoration_attachedCoinDiffersFromInputLimit_returnsNull() {
        val swaps = listOf(
            exactInputSingle(tokenIn = weth),
            exactOutputSingle(tokenIn = weth),
            ExactInputMethod(path(weth, otherToken), sender, INPUT, OUTPUT),
            ExactOutputMethod(path(otherToken, weth), sender, OUTPUT, INPUT),
        )

        swaps.forEach { swap ->
            val name = swap::class.simpleName

            assertEquals(name, SwapDecoration.Token.EvmCoin, decorate(listOf(swap), INPUT)?.tokenIn)
            assertNull(name, decorate(listOf(swap), INPUT - BigInteger.ONE))
            assertNull(name, decorate(listOf(swap), INPUT + BigInteger.ONE))
        }
    }

    @Test
    fun decoration_nativeFundedRoundTripWithUnwrap_returnsNull() {
        val roundTrip = ExactInputMethod(path(weth, otherToken, weth), router, INPUT, OUTPUT)

        listOf(INPUT, INPUT + BigInteger.ONE).forEach { value ->
            assertNull(decorate(listOf(roundTrip, unwrap, RefundETHMethod()), value))
        }
    }

    @Test
    fun decoration_exactOutputWithPriceLimit_returnsNull() {
        assertNotNull(decorate(listOf(exactOutputSingle())))
        assertNull(decorate(listOf(exactOutputSingle(sqrtPriceLimitX96 = BigInteger.ONE))))
    }

    @Test
    fun decoration_pathWithIncompleteHop_returnsNull() {
        val validPath = path(token, otherToken)
        val paths = listOf(0, 20, 42, 63).map { validPath.copyOf(it) }

        assertNotNull(decorate(listOf(ExactInputMethod(validPath, sender, INPUT, OUTPUT))))
        paths.forEach { path ->
            assertNull("${path.size}", decorate(listOf(ExactInputMethod(path, sender, INPUT, OUTPUT))))
            assertNull("${path.size}", decorate(listOf(ExactOutputMethod(path, sender, OUTPUT, INPUT))))
        }
    }

    private fun decorate(
        methods: List<ContractMethod>,
        value: BigInteger = BigInteger.ZERO,
        to: Address = router,
    ): SwapDecoration? {
        val input = (methods.singleOrNull() ?: MulticallMethod(methods)).encodedABI()
        val contractMethod = requireNotNull(UniswapV3ContractMethodFactories.createMethodFromInput(input))

        return UniswapV3TransactionDecorator(weth)
            .decoration(sender, to, value, contractMethod, emptyList(), emptyList()) as SwapDecoration?
    }

    private fun exactInputSingle(
        tokenIn: Address = token,
        tokenOut: Address = otherToken,
        recipient: Address = sender,
    ) = ExactInputSingleMethod(tokenIn, tokenOut, FEE, recipient, INPUT, OUTPUT, BigInteger.ZERO)

    private fun exactOutputSingle(
        tokenIn: Address = token,
        sqrtPriceLimitX96: BigInteger = BigInteger.ZERO,
    ) = ExactOutputSingleMethod(tokenIn, otherToken, FEE, sender, OUTPUT, INPUT, sqrtPriceLimitX96)

    private fun path(vararg tokens: Address) =
        SwapPath(tokens.toList().zipWithNext { a, b -> SwapPathItem(a, b, FeeAmount.MEDIUM_UNISWAP) }).abiEncodePacked()

    companion object {
        init {
            Security.addProvider(InternalBouncyCastleProvider.getInstance())
        }

        private val INPUT = 1000.toBigInteger()
        private val OUTPUT = 2000.toBigInteger()
        private val FEE = 3000.toBigInteger()

        private val sender = Address("0x61384196310fc3ccca28519de129d535b3d52381")
        private val stranger = Address("0x1c13522ca36e5e13c591c0803083d5bb9282fe48")
        private val router = Address("0x68b3465833fb72A70ecDF485E0e4C7bD8665Fc45")
        private val weth = Address("0xC02aaA39b223FE8D0A0e5C4F27eAD9083C756Cc2")
        private val token = Address("0x6B175474E89094C44Da98b954EedeAC495271d0F")
        private val otherToken = Address("0xA0b86991c6218b36c1d19d4a2e9eb0ce3606eb48")
        private val unwrap = UnwrapWETH9Method(OUTPUT, stranger)
    }
}
