package io.github.solanachetis.jupiter.android

import com.solana.mobilewalletadapter.clientlib.ActivityResultSender
import com.solana.mobilewalletadapter.clientlib.protocol.JsonRpc20Client
import com.solana.mobilewalletadapter.common.ProtocolContract
import io.github.solanachetis.jupiter.HttpResult
import io.github.solanachetis.jupiter.JupiterApiException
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
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.Base64

class JupiterAndroidClientTest {

    private val taker = "Cs3ZAwhgDGYSNFNssLLJDU1TNQYR6se9V1fovCiSt1iP"
    private val sampleTxB64 = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))

    private fun fakeTransport(
        shieldJson: String = """{"warnings":{"${JupiterConstants.SOL_MINT}":[],"${JupiterConstants.USDC_MINT}":[]}}""",
        orderJson: String = """{"requestId":"req-123","inputMint":"${JupiterConstants.SOL_MINT}","outputMint":"${JupiterConstants.USDC_MINT}","inAmount":"100000000","outAmount":"5854399","taker":"$taker","transaction":"$sampleTxB64"}""",
        executeJson: String = """{"status":"Success","signature":"5eykt4UsFv8P8NJdTREpY1vzqKqZKvdpKuc147dw2N9d","inputAmountResult":"100000000","outputAmountResult":"5854399"}""",
        quoteJson: String = """{"inputMint":"${JupiterConstants.SOL_MINT}","outputMint":"${JupiterConstants.USDC_MINT}","inAmount":"100000000","outAmount":"5854615","otherAmountThreshold":"5825342","swapMode":"ExactIn","slippageBps":50,"priceImpactPct":"0"}""",
        swapJson: String = """{"swapTransaction":"$sampleTxB64","lastValidBlockHeight":485062000}"""
    ): JupiterHttpTransport = object : JupiterHttpTransport {
        override suspend fun get(url: String, headers: Map<String, String>): HttpResult = when {
            url.contains("/ultra/v1/shield") -> HttpResult(200, shieldJson)
            url.contains("/swap/v2/order") -> HttpResult(200, orderJson)
            url.contains("/swap/v1/quote") -> HttpResult(200, quoteJson)
            else -> HttpResult(404, "{}")
        }

        override suspend fun postJson(url: String, body: String, headers: Map<String, String>): HttpResult = when {
            url.contains("/swap/v2/execute") -> HttpResult(200, executeJson)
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
            jupiter = JupiterClient.keyless(fakeTransport()),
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
            jupiter = JupiterClient.keyless(fakeTransport()),
            gateway = FakeMwaSwapGateway()
        )

        val outcome = client.swapViaMwaSendInternal(
            sender = null,
            quoteRequest = SwapQuoteRequest(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT, 100_000_000L),
            userPublicKey = taker
        )

        // The wallet only sent the transaction: this must not be reported as a completed swap.
        assertTrue(outcome is JupiterSwapOutcome.Submitted)
        val signature = (outcome as JupiterSwapOutcome.Submitted).signature
        assertEquals("3LVDVKXnWmsjeLry6X2B7UtW3vxftbEPZtK3DBNmnP2q", signature)
        assertEquals(JupiterSwapState.Submitted(signature), client.state.value)
    }

    @Test
    fun `ShieldGuardPolicy blocks swap before wallet opens when critical warning is present`() = runTest {
        var walletOpened = false
        val criticalShield = """{"warnings":{"${JupiterConstants.SOL_MINT}":[],"${JupiterConstants.USDC_MINT}":[{"type":"HONEYPOT","message":"Cannot sell token","severity":"critical"}]}}"""
        val client = JupiterAndroidClient(
            jupiter = JupiterClient.keyless(fakeTransport(shieldJson = criticalShield)),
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
            jupiter = JupiterClient.keyless(fakeTransport()),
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
            jupiter = JupiterClient.keyless(fakeTransport()),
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
            jupiter = JupiterClient.keyless(fakeTransport()),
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

    private val ultraRequest =
        UltraOrderRequest(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT, 100_000_000L, taker = taker)
    private val quoteRequest = SwapQuoteRequest(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT, 100_000_000L)

    /** Answers `/execute` with [execute], given the 1-based attempt number, and records the bodies. */
    private fun executeTransport(bodies: MutableList<String>, execute: (Int) -> HttpResult): JupiterHttpTransport {
        val base = fakeTransport()
        return object : JupiterHttpTransport by base {
            override suspend fun postJson(url: String, body: String, headers: Map<String, String>): HttpResult {
                if (!url.contains("/swap/v2/execute")) return base.postJson(url, body, headers)
                bodies += body
                return execute(bodies.size)
            }
        }
    }

    private val executeSuccess = HttpResult(200, """{"status":"Success","signature":"landed"}""")

    @Test
    fun `Ultra repeats the same request when the connection drops, and signs only once`() = runTest {
        val bodies = mutableListOf<String>()
        var signCount = 0
        val client = JupiterAndroidClient(
            JupiterClient.keyless(executeTransport(bodies) { attempt ->
                when (attempt) {
                    1 -> throw JupiterApiException("connection dropped")
                    2 -> HttpResult(503, "{}")
                    3 -> HttpResult(200, "{}")
                    else -> executeSuccess
                }
            }),
            FakeMwaSwapGateway(onSign = { signCount++; MwaSignResult.Signed(it) })
        )

        val outcome = client.swapViaUltraInternal(sender = null, request = ultraRequest)

        assertEquals("landed", (outcome as JupiterSwapOutcome.Success).signature)
        assertEquals(4, bodies.size)
        assertEquals(1, bodies.toSet().size)
        assertEquals(1, signCount)
    }

    @Test
    fun `Ultra reports Unknown, not Failure, when the status stays unreachable`() = runTest {
        val client = JupiterAndroidClient(
            JupiterClient.keyless(executeTransport(mutableListOf()) { throw JupiterApiException("offline") }),
            FakeMwaSwapGateway()
        )
        val outcome = client.swapViaUltraInternal(sender = null, request = ultraRequest)
        assertTrue(outcome is JupiterSwapOutcome.Unknown)
        assertTrue(client.state.value is JupiterSwapState.Unknown)
    }

    @Test
    fun `Ultra reports explicit failures without retrying`() = runTest {
        val answers = listOf(
            HttpResult(200, """{"status":"Failed","code":-1,"error":"slippage"}"""),
            HttpResult(400, """{"error":"invalid transaction"}""")
        )
        for (answer in answers) {
            val bodies = mutableListOf<String>()
            val client = JupiterAndroidClient(
                JupiterClient.keyless(executeTransport(bodies) { answer }),
                FakeMwaSwapGateway()
            )
            assertTrue(client.swapViaUltraInternal(sender = null, request = ultraRequest) is JupiterSwapOutcome.Failure)
            assertEquals(1, bodies.size)
        }
    }

    private fun failed(code: Int?) = HttpResult(200, """{"status":"Failed","signature":"sig","code":$code}""")

    /** Outcome of an Ultra swap whose `/execute` gets these answers, the last one repeated forever. */
    private suspend fun ultraOutcome(vararg answers: () -> HttpResult): JupiterSwapOutcome =
        JupiterAndroidClient(
            JupiterClient.keyless(executeTransport(mutableListOf()) { answers[minOf(it, answers.size) - 1]() }),
            FakeMwaSwapGateway()
        ).swapViaUltraInternal(sender = null, request = ultraRequest)

    private val refusals = listOf(-1, -2, -3, -1002, -1003, -1004, -1005, -2002, -2003, -2004)
    private val inconclusive = listOf(-1000, -1001, -2000, -2001, -9999, 0, null)

    @Test
    fun `after a lost answer, no refusal is reported as a failure`() = runTest {
        for (code in refusals + inconclusive) {
            for (repeated in listOf(failed(code), HttpResult(400, """{"code":$code,"error":"x"}"""), HttpResult(400, "{}"))) {
                for (lost in listOf(JupiterApiException("dropped"), IOException("dropped"))) {
                    val outcome = ultraOutcome({ throw lost }, { repeated })
                    assertTrue(outcome is JupiterSwapOutcome.Unknown, "code $code: $outcome")
                }
            }
        }
    }

    @Test
    fun `a first answer is a failure only when it proves that nothing was swapped`() = runTest {
        for (code in refusals) {
            assertTrue(ultraOutcome({ failed(code) }) is JupiterSwapOutcome.Failure, "code $code")
            assertTrue(ultraOutcome({ HttpResult(400, """{"code":$code}""") }) is JupiterSwapOutcome.Failure, "HTTP, code $code")
        }
        val expired = """{"code":-1,"error":"Order not found, it might have expired"}"""
        assertTrue(ultraOutcome({ HttpResult(200, expired) }) is JupiterSwapOutcome.Failure)
        for (code in inconclusive) {
            val outcome = ultraOutcome({ failed(code) })
            assertEquals("sig", (outcome as JupiterSwapOutcome.Unknown).signature, "code $code")
            assertTrue(ultraOutcome({ failed(code) }, { executeSuccess }) is JupiterSwapOutcome.Success, "code $code")
        }
        for (status in listOf(408, 409, 429, 499, 500)) {
            assertTrue(ultraOutcome({ HttpResult(status, "{}") }) is JupiterSwapOutcome.Unknown, "HTTP $status")
        }
        assertTrue(ultraOutcome({ HttpResult(400, """{"code":-1001}""") }) is JupiterSwapOutcome.Unknown)
    }

    @Test
    fun `a failure on the chain is final, even after a lost answer`() = runTest {
        assertTrue(ultraOutcome({ throw IOException("dropped") }, { failed(6001) }) is JupiterSwapOutcome.Failure)
    }

    @Test
    fun `the signature of an HTTP error is given to the user`() = runTest {
        val outcome = ultraOutcome({ HttpResult(500, """{"signature":"sig","error":"x"}""") }, { throw IOException("offline") })
        assertEquals("sig", (outcome as JupiterSwapOutcome.Unknown).signature)
    }

    @Test
    fun `a network error before signing is a plain failure`() = runTest {
        val base = fakeTransport()
        val offline = object : JupiterHttpTransport by base {
            override suspend fun get(url: String, headers: Map<String, String>): HttpResult = throw IOException("offline")
        }
        val client = JupiterAndroidClient(JupiterClient.keyless(offline), FakeMwaSwapGateway())
        assertTrue(client.swapViaUltraInternal(null, ultraRequest) is JupiterSwapOutcome.Failure)
    }

    @Test
    fun `Success reports what really left and reached the wallet`() = runTest {
        val json = """{"status":"Success","signature":"s","inputAmountResult":"99","outputAmountResult":"2103","totalInputAmount":"100","totalOutputAmount":"2101"}"""
        val client = JupiterAndroidClient(JupiterClient.keyless(fakeTransport(executeJson = json)), FakeMwaSwapGateway())
        val outcome = client.swapViaUltraInternal(sender = null, request = ultraRequest) as JupiterSwapOutcome.Success
        assertEquals("100" to "2101", outcome.inAmount to outcome.outAmount)
    }

    @Test
    fun `strict policy lets USDC through but still blocks other warnings`() = runTest {
        fun shield(type: String) =
            """{"warnings":{"${JupiterConstants.SOL_MINT}":[],"${JupiterConstants.USDC_MINT}":[{"type":"$type","message":"m","severity":"warning"}]}}"""
        suspend fun swap(type: String, review: (SwapReviewContext) -> Unit = {}) =
            JupiterAndroidClient(JupiterClient.keyless(fakeTransport(shieldJson = shield(type))), FakeMwaSwapGateway())
                .swapViaUltraInternal(null, ultraRequest, ShieldGuardPolicy.BLOCK_WARNINGS_AND_CRITICAL, { review(it); true })

        var shown = 0
        assertTrue(swap("HAS_FREEZE_AUTHORITY") { shown = it.shieldWarnings.values.sumOf { w -> w.size } } is JupiterSwapOutcome.Success)
        assertEquals(1, shown, "the warning must stay visible in the review")
        assertTrue(swap("NOT_VERIFIED") is JupiterSwapOutcome.BlockedByShield)
    }

    @Test
    fun `MWA send timeout and interruption report Unknown instead of Cancelled`() = runTest {
        val client = JupiterAndroidClient(
            JupiterClient.keyless(fakeTransport()),
            FakeMwaSwapGateway(onSend = { delay(5_000); MwaSendResult.Sent("late") })
        )

        val outcome = client.swapViaMwaSendInternal(null, quoteRequest, taker, timeoutMs = 50L)
        assertTrue(outcome is JupiterSwapOutcome.Unknown)

        client.resetState()
        val job = launch { client.swapViaMwaSendInternal(null, quoteRequest, taker) }
        delay(50)
        job.cancel()
        job.join()
        assertTrue(client.state.value is JupiterSwapState.Unknown)
    }

    @Test
    fun `send failures are Unknown once the wallet has the request`() {
        val dropped = IOException("closed")
        assertTrue(classifySendFailure(true, "IO error while sending operation", dropped) is MwaSendResult.Unknown)
        assertTrue(classifySendFailure(true, "Request was cancelled", CancellationException()) is MwaSendResult.Unknown)
        assertTrue(classifySendFailure(false, "Request was cancelled", CancellationException()) is MwaSendResult.Cancelled)
        assertTrue(classifySendFailure(false, "No connection", dropped) is MwaSendResult.Failed)

        // Explicit answers from the wallet are certain.
        fun answer(code: Int) = JsonRpc20Client.JsonRpc20RemoteException(code, "remote", null)
        assertTrue(classifySendFailure(true, "declined", answer(ProtocolContract.ERROR_NOT_SIGNED)) is MwaSendResult.Cancelled)
        assertTrue(classifySendFailure(true, "invalid", answer(ProtocolContract.ERROR_INVALID_PAYLOADS)) is MwaSendResult.Failed)
        assertTrue(classifySendFailure(true, "not submitted", answer(ProtocolContract.ERROR_NOT_SUBMITTED)) is MwaSendResult.Unknown)
    }

    @Test
    fun `reads the wallet answer wrapped by the Mobile Wallet Adapter client`() {
        // Exact shape seen on a Seeker with clientlib-ktx 2.0.7 when the user taps Decline.
        val message = "Failed establishing local association with wallet"
        fun wrapped(error: Exception) = ExecutionException(error)
        fun answer(code: Int) = wrapped(JsonRpc20Client.JsonRpc20RemoteException(code, "remote", null))

        val declined = answer(ProtocolContract.ERROR_NOT_SIGNED)
        assertTrue(classifySendFailure(true, message, declined) is MwaSendResult.Cancelled)
        assertTrue(classifySignFailure(message, declined) is MwaSignResult.Cancelled)

        val invalid = answer(ProtocolContract.ERROR_INVALID_PAYLOADS)
        assertTrue(classifySendFailure(true, message, invalid) is MwaSendResult.Failed)
        assertTrue(classifySignFailure(message, invalid) is MwaSignResult.Failed)

        // Still uncertain: the wallet may have broadcast the transaction.
        for (error in listOf(answer(ProtocolContract.ERROR_NOT_SUBMITTED), wrapped(IOException("closed")))) {
            assertTrue(classifySendFailure(true, message, error) is MwaSendResult.Unknown)
        }
    }

    @Test
    fun `a second swap is refused while one is running, then allowed`() = runTest {
        var walletOpened = 0
        val client = JupiterAndroidClient(
            JupiterClient.keyless(fakeTransport()),
            FakeMwaSwapGateway(onSend = { walletOpened++; delay(1_000); MwaSendResult.Sent("sent") })
        )

        val first = launch { client.swapViaMwaSendInternal(null, quoteRequest, taker) }
        delay(50)
        assertEquals(JupiterSwapOutcome.AlreadyInProgress, client.swapViaMwaSendInternal(null, quoteRequest, taker))
        assertEquals(JupiterSwapState.AwaitingWalletSignature, client.state.value)
        first.join()
        assertEquals(1, walletOpened)

        assertTrue(client.swapViaMwaSendInternal(null, quoteRequest, taker) is JupiterSwapOutcome.Submitted)
        assertEquals(2, walletOpened)
    }

    @Test
    fun `blocks the swap when Shield says nothing about a mint`() = runTest {
        for (json in listOf("{}", """{"warnings":{"${JupiterConstants.SOL_MINT}":[]}}""")) {
            var walletOpened = false
            val client = JupiterAndroidClient(
                JupiterClient.keyless(fakeTransport(shieldJson = json)),
                FakeMwaSwapGateway(onSend = { walletOpened = true; MwaSendResult.Sent("sent") })
            )
            val outcome = client.swapViaMwaSendInternal(null, quoteRequest, taker)
            assertTrue(outcome is JupiterSwapOutcome.BlockedByShield)
            assertTrue(JupiterConstants.USDC_MINT in (outcome as JupiterSwapOutcome.BlockedByShield).uncheckedMints)
            assertFalse(walletOpened)
        }
    }

    @Test
    fun `review shows the guaranteed minimum and slippage`() = runTest {
        var reviewed: SwapReviewContext? = null
        val client = JupiterAndroidClient(JupiterClient.keyless(fakeTransport()), FakeMwaSwapGateway())
        client.swapViaMwaSendInternal(null, quoteRequest, taker, onReviewTransaction = { reviewed = it; true })
        assertEquals("5825342", reviewed?.minimumOutAmount)
        assertEquals(50, reviewed?.slippageBps)
    }
}
