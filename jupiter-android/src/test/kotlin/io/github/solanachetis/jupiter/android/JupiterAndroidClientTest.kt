package io.github.solanachetis.jupiter.android

import com.solana.mobilewalletadapter.clientlib.ActivityResultSender
import io.github.solanachetis.jupiter.HttpResult
import io.github.solanachetis.jupiter.JupiterClient
import io.github.solanachetis.jupiter.JupiterConstants
import io.github.solanachetis.jupiter.JupiterHttpTransport
import io.github.solanachetis.jupiter.models.SwapQuoteRequest
import io.github.solanachetis.jupiter.models.UltraOrderRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.Base64

class JupiterAndroidClientTest {

    private val taker = "Cs3ZAwhgDGYSNFNssLLJDU1TNQYR6se9V1fovCiSt1iP"
    private val sampleTxB64 = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))

    private fun fakeTransport(
        shieldJson: String = """{"warnings":{"${JupiterConstants.SOL_MINT}":[],"${JupiterConstants.USDC_MINT}":[]}}""",
        orderJson: String = """{"requestId":"req-123","inputMint":"${JupiterConstants.SOL_MINT}","outputMint":"${JupiterConstants.USDC_MINT}","inAmount":"100000000","outAmount":"5854399","transaction":"$sampleTxB64"}""",
        executeJson: String = """{"status":"Success","signature":"5eykt4UsFv8P8NJdTREpY1vzqKqZKvdpKuc147dw2N9d","inputAmountResult":"100000000","outputAmountResult":"5854399"}""",
        quoteJson: String = """{"inputMint":"${JupiterConstants.SOL_MINT}","outputMint":"${JupiterConstants.USDC_MINT}","inAmount":"100000000","outAmount":"5854615","otherAmountThreshold":"5825342","swapMode":"ExactIn","slippageBps":50,"priceImpactPct":"0"}""",
        swapJson: String = """{"swapTransaction":"$sampleTxB64","lastValidBlockHeight":485062000}"""
    ): JupiterHttpTransport = object : JupiterHttpTransport {
        override suspend fun get(url: String, headers: Map<String, String>): HttpResult = when {
            url.contains("/ultra/v1/shield") -> HttpResult(200, shieldJson)
            url.contains("/ultra/v1/order") -> HttpResult(200, orderJson)
            url.contains("/swap/v1/quote") -> HttpResult(200, quoteJson)
            else -> HttpResult(404, "{}")
        }

        override suspend fun postJson(url: String, body: String, headers: Map<String, String>): HttpResult = when {
            url.contains("/ultra/v1/execute") -> HttpResult(200, executeJson)
            url.contains("/swap/v1/swap") -> HttpResult(200, swapJson)
            else -> HttpResult(404, "{}")
        }
    }

    private class FakeMwaSwapGateway(
        private val onSign: suspend (ByteArray) -> MwaSignResult = { MwaSignResult.Signed(it + byteArrayOf(9)) },
        private val onSend: suspend (ByteArray) -> MwaSendResult = { MwaSendResult.Sent("3LVDVKXnWmsjeLry6X2B7UtW3vxftbEPZtK3DBNmnP2q") }
    ) : MwaSwapGateway {
        override suspend fun signTransaction(sender: ActivityResultSender?, unsignedTxBytes: ByteArray) =
            onSign(unsignedTxBytes)

        override suspend fun signAndSendTransaction(sender: ActivityResultSender?, unsignedTxBytes: ByteArray) =
            onSend(unsignedTxBytes)
    }

    @Test
    fun `swapViaUltra runs Shield, Order, Review, MWA sign, and Execute end to end`() = runTest {
        var reviewCalled = false
        val client = JupiterAndroidClient(
            jupiter = JupiterClient.lite(fakeTransport()),
            gateway = FakeMwaSwapGateway()
        )

        val outcome = client.swapViaUltraInternal(
            sender = null,
            request = UltraOrderRequest(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT, 100_000_000L, taker = taker),
            shieldPolicy = ShieldGuardPolicy.BLOCK_CRITICAL,
            onReviewTransaction = { ctx ->
                reviewCalled = true
                assertEquals(sampleTxB64, ctx.unsignedTransactionBase64)
                true
            }
        )

        assertTrue(reviewCalled)
        assertTrue(outcome is JupiterSwapOutcome.Success)
        val ok = outcome as JupiterSwapOutcome.Success
        assertEquals("5eykt4UsFv8P8NJdTREpY1vzqKqZKvdpKuc147dw2N9d", ok.signature)
        assertEquals(JupiterSwapState.Completed(ok.signature), client.state.value)
    }

    @Test
    fun `swapViaMwaSend completes Swap v1 flow using MWA 2_0 signAndSendTransactions`() = runTest {
        val client = JupiterAndroidClient(
            jupiter = JupiterClient.lite(fakeTransport()),
            gateway = FakeMwaSwapGateway()
        )

        val outcome = client.swapViaMwaSendInternal(
            sender = null,
            quoteRequest = SwapQuoteRequest(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT, 100_000_000L),
            userPublicKey = taker
        )

        assertTrue(outcome is JupiterSwapOutcome.Success)
        assertEquals("3LVDVKXnWmsjeLry6X2B7UtW3vxftbEPZtK3DBNmnP2q", (outcome as JupiterSwapOutcome.Success).signature)
    }

    @Test
    fun `ShieldGuardPolicy blocks swap before wallet opens when critical warning is present`() = runTest {
        var walletOpened = false
        val criticalShield = """{"warnings":{"${JupiterConstants.SOL_MINT}":[],"${JupiterConstants.USDC_MINT}":[{"type":"HONEYPOT","message":"Cannot sell token","severity":"critical"}]}}"""
        val client = JupiterAndroidClient(
            jupiter = JupiterClient.lite(fakeTransport(shieldJson = criticalShield)),
            gateway = FakeMwaSwapGateway(onSign = {
                walletOpened = true
                MwaSignResult.Signed(it)
            })
        )

        val outcome = client.swapViaUltraInternal(
            sender = null,
            request = UltraOrderRequest(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT, 100_000_000L, taker = taker),
            shieldPolicy = ShieldGuardPolicy.BLOCK_CRITICAL
        )

        assertTrue(outcome is JupiterSwapOutcome.BlockedByShield)
        assertFalse(walletOpened, "Wallet must NOT open when blocked by Shield")
        assertEquals(JupiterSwapState.Idle, client.state.value)
    }

    @Test
    fun `rejecting in pre-sign review hook aborts swap cleanly before opening wallet`() = runTest {
        var walletOpened = false
        val client = JupiterAndroidClient(
            jupiter = JupiterClient.lite(fakeTransport()),
            gateway = FakeMwaSwapGateway(onSign = {
                walletOpened = true
                MwaSignResult.Signed(it)
            })
        )

        val outcome = client.swapViaUltraInternal(
            sender = null,
            request = UltraOrderRequest(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT, 100_000_000L, taker = taker),
            onReviewTransaction = { false }
        )

        assertEquals(JupiterSwapOutcome.RejectedInReview, outcome)
        assertFalse(walletOpened)
        assertEquals(JupiterSwapState.Idle, client.state.value)
    }

    @Test
    fun `external coroutine cancellation resets state to Idle instead of sticking on AwaitingWalletSignature`() = runTest {
        val client = JupiterAndroidClient(
            jupiter = JupiterClient.lite(fakeTransport()),
            gateway = FakeMwaSwapGateway(onSign = {
                delay(10_000)
                MwaSignResult.Signed(it)
            })
        )

        val job = launch {
            client.swapViaUltraInternal(
                sender = null,
                request = UltraOrderRequest(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT, 100_000_000L, taker = taker)
            )
        }
        delay(50)
        assertEquals(JupiterSwapState.AwaitingWalletSignature, client.state.value)

        job.cancel(CancellationException("screen closed"))
        job.join()

        assertEquals(JupiterSwapState.Idle, client.state.value)
    }

    @Test
    fun `timeout returns Cancelled and resets state to Idle`() = runTest {
        val client = JupiterAndroidClient(
            jupiter = JupiterClient.lite(fakeTransport()),
            gateway = FakeMwaSwapGateway(onSign = {
                delay(5_000)
                MwaSignResult.Signed(it)
            })
        )

        val outcome = client.swapViaUltraInternal(
            sender = null,
            request = UltraOrderRequest(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT, 100_000_000L, taker = taker),
            timeoutMs = 50L
        )

        assertTrue(outcome is JupiterSwapOutcome.Cancelled)
        assertEquals(JupiterSwapState.Idle, client.state.value)
    }
}
