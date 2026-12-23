package io.github.solanachetis.jupiter

import io.github.solanachetis.jupiter.models.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class JupiterClientTest {

    companion object {
        // Captured verbatim from live https://lite-api.jup.ag/ultra/v1/order
        const val LIVE_ULTRA_ORDER_JSON = """
            {"swapType":"aggregator","inAmount":"100000000","outAmount":"5854399","otherAmountThreshold":"5854399","swapMode":"ExactIn","slippageBps":0,"priceImpactPct":"-0.00011376411913579656","routePlan":[{"percent":100,"bps":10000,"usdValue":5.851466297768219,"swapInfo":{"ammKey":"DynamicSwap11111111111111111111111111111112","label":"Dynamic Swap","inputMint":"So11111111111111111111111111111111111111112","outputMint":"EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v","inAmount":"100000000","outAmount":"5855570"}}],"feeMint":"So11111111111111111111111111111111111111112","feeBps":2,"platformFee":{"feeBps":2,"feeMint":"So11111111111111111111111111111111111111112"},"signatureFeeLamports":0,"prioritizationFeeLamports":0,"rentFeeLamports":0,"transaction":null,"gasless":false,"taker":null,"inputMint":"So11111111111111111111111111111111111111112","outputMint":"EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v","router":"metis","requestId":"01a2a3af-3084-70ce-aec8-e76bf14e1de1","inUsdValue":5.852132060417139,"outUsdValue":5.851466297768219,"swapUsdValue":5.851466297768219,"priceImpact":-0.011376411913579656,"mode":"ultra"}
        """

        // Captured verbatim from live https://lite-api.jup.ag/ultra/v1/shield
        const val LIVE_SHIELD_JSON = """
            {"warnings":{"EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v":[{"type":"HAS_FREEZE_AUTHORITY","message":"The authority's owner has the ability to freeze your token account, preventing you from further trading","severity":"warning"},{"type":"HAS_MINT_AUTHORITY","message":"The authority's owner has the ability to mint more tokens","severity":"info"}],"So11111111111111111111111111111111111111112":[]}}
        """

        // Captured verbatim from live https://lite-api.jup.ag/swap/v1/quote
        const val LIVE_SWAP_QUOTE_JSON = """
            {"inputMint":"So11111111111111111111111111111111111111112","inAmount":"100000000","outputMint":"EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v","outAmount":"5854615","otherAmountThreshold":"5825342","swapMode":"ExactIn","slippageBps":50,"platformFee":null,"priceImpactPct":"0","routePlan":[{"swapInfo":{"ammKey":"AVBj9qZtTU3RsDM49naJzsftL4CitsLtyu7WVS8VCtia","label":"Meteora DLMM Pro","inputMint":"So11111111111111111111111111111111111111112","outputMint":"EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v","inAmount":"100000000","outAmount":"5854615"},"percent":100,"bps":null}],"contextSlot":485061584,"swapUsdValue":"5.851277793608310"}
        """

        // Captured verbatim from live https://lite-api.jup.ag/price/v3
        const val LIVE_PRICE_V3_JSON = """
            {"EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v":{"createdAt":"2024-06-05T08:55:25.527Z","liquidity":475834267.81970906,"usdPrice":0.9994897040257368,"blockId":485061660,"decimals":6,"priceChange24h":-0.02144923775927291},"So11111111111111111111111111111111111111112":{"createdAt":"2024-06-05T08:55:25.527Z","liquidity":815118483.2184185,"usdPrice":58.52447479292615,"blockId":485061643,"decimals":9,"priceChange24h":2.4116327311922015}}
        """
    }

    private fun fakeTransport(
        onGet: (String, Map<String, String>) -> HttpResult = { _, _ -> HttpResult(404, "{}") },
        onPost: (String, String, Map<String, String>) -> HttpResult = { _, _, _ -> HttpResult(404, "{}") }
    ): JupiterHttpTransport = object : JupiterHttpTransport {
        override suspend fun get(url: String, headers: Map<String, String>): HttpResult = onGet(url, headers)
        override suspend fun postJson(url: String, body: String, headers: Map<String, String>): HttpResult =
            onPost(url, body, headers)
    }

    @Test
    fun `parses live Ultra order, Shield, Price v3, Holdings, and Tokens v2 responses`() = runTest {
        var capturedHeaders: Map<String, String> = emptyMap()
        val transport = fakeTransport(
            onGet = { url, headers ->
                capturedHeaders = headers
                when {
                    url.contains("/swap/v2/order") -> HttpResult(200, LIVE_ULTRA_ORDER_JSON)
                    url.contains("/ultra/v1/shield") -> HttpResult(200, LIVE_SHIELD_JSON)
                    url.contains("/ultra/v1/holdings/") -> HttpResult(200, """{"amount":"500000000","uiAmount":0.5,"uiAmountString":"0.5","tokens":{}}""")
                    url.contains("/price/v3") -> HttpResult(200, LIVE_PRICE_V3_JSON)
                    url.contains("/tokens/v2/search") -> HttpResult(200, """[{"id":"${JupiterConstants.USDC_MINT}","name":"USD Coin","symbol":"USDC","decimals":6,"isVerified":true,"organicScore":100.0}]""")
                    else -> HttpResult(404, """{"error":"not found"}""")
                }
            }
        )

        val client = JupiterClient.pro(apiKey = "secret-key-123", transport = transport)

        val order = client.getUltraOrder(
            UltraOrderRequest(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT, 100_000_000L)
        )
        assertEquals("secret-key-123", capturedHeaders["x-api-key"])
        assertEquals("01a2a3af-3084-70ce-aec8-e76bf14e1de1", order.requestId)
        assertEquals("5854399", order.outAmount)
        assertEquals("metis", order.router)
        assertFalse(order.hasSignableTransaction)

        val shield = client.getShield(listOf(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT))
        assertTrue(shield.warningsFor(JupiterConstants.SOL_MINT).isEmpty())
        assertTrue(shield.hasWarningsOrHigher(JupiterConstants.USDC_MINT))
        assertFalse(shield.hasCriticalWarnings(JupiterConstants.USDC_MINT))

        val holdings = client.getHoldings("Cs3ZAwhgDGYSNFNssLLJDU1TNQYR6se9V1fovCiSt1iP")
        assertEquals("500000000", holdings.amount)

        val prices = client.getPrices(listOf(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT))
        assertEquals(58.52447479292615, prices[JupiterConstants.SOL_MINT]?.usdPrice)

        val tokens = client.searchTokens("USDC")
        assertEquals(1, tokens.size)
        assertEquals("USDC", tokens.first().symbol)
        assertTrue(tokens.first().isVerified)
    }

    @Test
    fun `Swap v1 forwards unmodified rawQuote JSON to buildSwapTransaction`() = runTest {
        var postedBody = ""
        val transport = fakeTransport(
            onGet = { _, _ -> HttpResult(200, LIVE_SWAP_QUOTE_JSON) },
            onPost = { _, body, _ ->
                postedBody = body
                HttpResult(200, """{"swapTransaction":"AQIDBA==","lastValidBlockHeight":485062000}""")
            }
        )
        val client = JupiterClient.keyless(transport)

        val quote = client.getSwapQuote(
            SwapQuoteRequest(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT, 100_000_000L, slippageBps = 50)
        )
        assertEquals("5854615", quote.outAmount)
        assertEquals("Meteora DLMM Pro", quote.routePlan.first().swapInfo.label)

        val tx = client.buildSwapTransaction(
            SwapTransactionRequest(
                userPublicKey = "Cs3ZAwhgDGYSNFNssLLJDU1TNQYR6se9V1fovCiSt1iP",
                quoteResponse = quote
            )
        )
        assertEquals("AQIDBA==", tx.swapTransaction)
        assertTrue(postedBody.contains("\"contextSlot\":485061584"))
    }

    @Test
    fun `HTTP 429 and API errors throw JupiterApiException without leaking API key`() = runTest {
        val secretKey = "super-secret-jup-key"
        val transport = fakeTransport(
            onGet = { _, _ -> HttpResult(429, """{"error":"Rate limit exceeded"}""") }
        )
        val client = JupiterClient.pro(apiKey = secretKey, transport = transport)

        val ex = assertThrows(JupiterApiException::class.java) {
            kotlinx.coroutines.runBlocking {
                client.getPrices(listOf(JupiterConstants.SOL_MINT))
            }
        }
        assertEquals(429, ex.httpStatus)
        assertTrue(ex.message!!.contains("Rate limit exceeded"))
        assertFalse(ex.message!!.contains(secretKey), "Exception message must never leak x-api-key")
    }

    private val orderRequest = UltraOrderRequest(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT, 100_000_000L)
    private val quoteRequest = SwapQuoteRequest(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT, 100_000_000L)

    @Test
    fun `parses split routes with fractional percentages`() = runTest {
        // Shape captured from a live split route: percent 70.82, bps 7082.
        val split = LIVE_ULTRA_ORDER_JSON.replace("\"percent\":100,\"bps\":10000", "\"percent\":70.82,\"bps\":7082")
        assertNotEquals(LIVE_ULTRA_ORDER_JSON, split)
        val order = JupiterClient.keyless(fakeTransport(onGet = { _, _ -> HttpResult(200, split) })).getUltraOrder(orderRequest)
        assertEquals(70.82, order.routePlan.single().percent)
    }

    @Test
    fun `rejects orders and quotes that do not match the request`() = runTest {
        val otherMint = JupiterConstants.JUP_MINT
        val wrongOrders = listOf(
            LIVE_ULTRA_ORDER_JSON.replace("\"outputMint\":\"${JupiterConstants.USDC_MINT}\",\"router\"", "\"outputMint\":\"$otherMint\",\"router\""),
            LIVE_ULTRA_ORDER_JSON.replace("{\"swapType\":\"aggregator\",\"inAmount\":\"100000000\"", "{\"swapType\":\"aggregator\",\"inAmount\":\"900000000\"")
        )
        for (json in wrongOrders) {
            assertNotEquals(LIVE_ULTRA_ORDER_JSON, json)
            val client = JupiterClient.keyless(fakeTransport(onGet = { _, _ -> HttpResult(200, json) }))
            assertTrue(runCatching { client.getUltraOrder(orderRequest) }.exceptionOrNull() is JupiterApiException)
        }

        val wrongQuotes = listOf(
            LIVE_SWAP_QUOTE_JSON.replace("\"slippageBps\":50", "\"slippageBps\":5000"),
            LIVE_SWAP_QUOTE_JSON.replace("\"swapMode\":\"ExactIn\"", "\"swapMode\":\"ExactOut\"")
        )
        for (json in wrongQuotes) {
            assertNotEquals(LIVE_SWAP_QUOTE_JSON, json)
            val client = JupiterClient.keyless(fakeTransport(onGet = { _, _ -> HttpResult(200, json) }))
            assertTrue(runCatching { client.getSwapQuote(quoteRequest) }.exceptionOrNull() is JupiterApiException)
        }
    }

    @Test
    fun `rejects an order prepared for another taker`() = runTest {
        val json = LIVE_ULTRA_ORDER_JSON.replace("\"taker\":null", "\"taker\":\"${JupiterConstants.JUP_MINT}\"")
        val client = JupiterClient.keyless(fakeTransport(onGet = { _, _ -> HttpResult(200, json) }))
        val request = orderRequest.copy(taker = "Cs3ZAwhgDGYSNFNssLLJDU1TNQYR6se9V1fovCiSt1iP")
        assertTrue(runCatching { client.getUltraOrder(request) }.exceptionOrNull() is JupiterApiException)
    }

    @Test
    fun `rejects a transaction that does not say which taker it is for`() = runTest {
        val request = orderRequest.copy(taker = "Cs3ZAwhgDGYSNFNssLLJDU1TNQYR6se9V1fovCiSt1iP")
        fun client(json: String) = JupiterClient.keyless(fakeTransport(onGet = { _, _ -> HttpResult(200, json) }))
        val unnamed = LIVE_ULTRA_ORDER_JSON.replace("\"transaction\":null", "\"transaction\":\"AQID\"")
        assertNotEquals(LIVE_ULTRA_ORDER_JSON, unnamed)
        assertTrue(runCatching { client(unnamed).getUltraOrder(request) }.exceptionOrNull() is JupiterApiException)
        // A price without a transaction is harmless.
        assertFalse(client(LIVE_ULTRA_ORDER_JSON).getUltraOrder(request).hasSignableTransaction)
    }

    @Test
    fun `HTTP errors keep Jupiter's code and signature`() = runTest {
        suspend fun error(body: String) = runCatching {
            JupiterClient.keyless(fakeTransport(onPost = { _, _, _ -> HttpResult(500, body) }))
                .executeUltraOrder(UltraExecuteRequest("AQID", "req"))
        }.exceptionOrNull() as JupiterApiException

        val known = error("""{"code":-1001,"signature":"sig","error":"unknown"}""")
        assertEquals(-1001, known.errorCode)
        assertEquals("sig", known.signature)
        for (body in listOf("", "<html>", "[]", """{"error":{"nested":1},"code":"x","signature":""}""")) {
            assertNull(error(body).errorCode)
            assertNull(error(body).signature)
        }
    }

    @Test
    fun `managed swaps use Swap v2, Shield and Holdings stay on v1`() = runTest {
        val urls = mutableListOf<String>()
        val client = JupiterClient.keyless(
            fakeTransport(
                onGet = { url, _ ->
                    urls += url.substringBefore('?')
                    HttpResult(200, if ("order" in url) LIVE_ULTRA_ORDER_JSON else if ("shield" in url) LIVE_SHIELD_JSON else "{}")
                },
                onPost = { url, _, _ -> urls += url; HttpResult(200, """{"status":"Success","signature":"s"}""") }
            )
        )
        client.getUltraOrder(orderRequest)
        client.executeUltraOrder(UltraExecuteRequest("AQID", "req"))
        client.getShield(listOf(JupiterConstants.SOL_MINT))
        client.getHoldings(JupiterConstants.JUP_MINT)
        val api = "https://api.jup.ag"
        assertEquals(
            listOf(
                "$api/swap/v2/order", "$api/swap/v2/execute",
                "$api/ultra/v1/shield", "$api/ultra/v1/holdings/${JupiterConstants.JUP_MINT}"
            ),
            urls
        )
    }

    @Test
    fun `only the freeze authority of USDC and USDT is an expected warning`() {
        val freeze = ShieldWarning("HAS_FREEZE_AUTHORITY", "can freeze", "warning")
        assertTrue(freeze.isExpectedFor(JupiterConstants.USDC_MINT))
        assertTrue(freeze.isExpectedFor(JupiterConstants.USDT_MINT))
        assertFalse(freeze.isExpectedFor(JupiterConstants.JUP_MINT))
        assertFalse(freeze.copy(severity = "critical").isExpectedFor(JupiterConstants.USDC_MINT))
        assertFalse(freeze.copy(type = "NOT_VERIFIED").isExpectedFor(JupiterConstants.USDC_MINT))
    }

    @Test
    fun `Shield distinguishes a clean mint from an unchecked one`() {
        val shield = ShieldResponse(mapOf(JupiterConstants.SOL_MINT to emptyList()))
        assertTrue(shield.isChecked(JupiterConstants.SOL_MINT))
        assertFalse(shield.isChecked(JupiterConstants.USDC_MINT))
    }

    @Test
    fun `keyless client uses the current Jupiter host without a key`() = runTest {
        var url = ""
        var headers: Map<String, String> = emptyMap()
        val client = JupiterClient.keyless(fakeTransport(onGet = { u, h -> url = u; headers = h; HttpResult(200, LIVE_SHIELD_JSON) }))
        client.getShield(listOf(JupiterConstants.SOL_MINT))
        assertTrue(url.startsWith("https://api.jup.ag/"))
        assertFalse(headers.containsKey("x-api-key"))
    }
}
