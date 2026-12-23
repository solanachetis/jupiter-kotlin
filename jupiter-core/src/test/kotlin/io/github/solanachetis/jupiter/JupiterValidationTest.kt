package io.github.solanachetis.jupiter

import io.github.solanachetis.jupiter.models.SwapQuoteRequest
import io.github.solanachetis.jupiter.models.UltraOrderRequest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class JupiterValidationTest {

    @Test
    fun `validates official mint addresses and Base58 roundtrip`() {
        assertEquals(JupiterConstants.SOL_MINT, JupiterValidation.requireSolanaAddress(JupiterConstants.SOL_MINT, "mint"))
        assertEquals(JupiterConstants.USDC_MINT, JupiterValidation.requireSolanaAddress(JupiterConstants.USDC_MINT, "mint"))

        val bytes = ByteArray(64) { i -> (i * 3).toByte() }
        val encoded = JupiterValidation.encodeBase58(bytes)
        assertArrayEquals(bytes, JupiterValidation.decodeBase58(encoded))
    }

    @Test
    fun `rejects query injection, invalid mints, identical mints, and non-positive amounts`() {
        // Query injection attempt in mint
        assertThrows(IllegalArgumentException::class.java) {
            UltraOrderRequest(
                inputMint = "${JupiterConstants.SOL_MINT}&feeBps=9999",
                outputMint = JupiterConstants.USDC_MINT,
                amount = "1000"
            )
        }
        // Identical input & output mints
        assertThrows(IllegalArgumentException::class.java) {
            UltraOrderRequest(
                inputMint = JupiterConstants.SOL_MINT,
                outputMint = JupiterConstants.SOL_MINT,
                amount = "1000"
            )
        }
        // Zero or negative amount
        assertThrows(IllegalArgumentException::class.java) {
            SwapQuoteRequest(
                inputMint = JupiterConstants.SOL_MINT,
                outputMint = JupiterConstants.USDC_MINT,
                amount = "0"
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            SwapQuoteRequest(
                inputMint = JupiterConstants.SOL_MINT,
                outputMint = JupiterConstants.USDC_MINT,
                amount = "-50"
            )
        }
        // Out-of-bounds slippage
        assertThrows(IllegalArgumentException::class.java) {
            SwapQuoteRequest(
                inputMint = JupiterConstants.SOL_MINT,
                outputMint = JupiterConstants.USDC_MINT,
                amount = "1000",
                slippageBps = 20_000
            )
        }
    }
}
