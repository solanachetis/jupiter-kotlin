package io.github.solanachetis.jupiter

import io.github.solanachetis.jupiter.models.SwapQuoteRequest
import io.github.solanachetis.jupiter.models.UltraOrderRequest
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * Opt-in live integration test against Jupiter's public API without a key (`https://api.jup.ag`).
 * Skipped during offline CI unless `JUPITER_LIVE=1` is set.
 *
 * Run manually:
 * `JUPITER_LIVE=1 gradle :jupiter-core:test --tests '*LiveTest'`
 */
class LiveTest {

    @Test
    fun `queries live Jupiter Ultra order, Shield, Swap quote, Price v3, and Tokens v2`() = runTest {
        assumeTrue(System.getenv("JUPITER_LIVE") == "1", "Set JUPITER_LIVE=1 to run live Jupiter API checks")

        JupiterClient.keyless().use { client ->
            val order = client.getUltraOrder(
                UltraOrderRequest(
                    inputMint = JupiterConstants.SOL_MINT,
                    outputMint = JupiterConstants.USDC_MINT,
                    amount = 100_000_000L
                )
            )
            assertTrue(order.requestId.isNotBlank())
            assertTrue(order.outAmount.toLong() > 0L)

            val shield = client.getShield(listOf(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT))
            assertTrue(shield.warnings.containsKey(JupiterConstants.SOL_MINT))

            val quote = client.getSwapQuote(
                SwapQuoteRequest(
                    inputMint = JupiterConstants.SOL_MINT,
                    outputMint = JupiterConstants.USDC_MINT,
                    amount = 100_000_000L
                )
            )
            assertTrue(quote.outAmount.toLong() > 0L)

            // Large enough to be split across several routes, which is where percent is fractional.
            val largeOrder = client.getUltraOrder(
                UltraOrderRequest(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT, 5_000_000_000_000L)
            )
            assertTrue(largeOrder.routePlan.isNotEmpty())

            val prices = client.getPrices(listOf(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT))
            assertTrue((prices[JupiterConstants.SOL_MINT]?.usdPrice ?: 0.0) > 0.0)

            val tokens = client.searchTokens("USDC")
            assertTrue(tokens.any { it.id == JupiterConstants.USDC_MINT })
        }
    }
}
