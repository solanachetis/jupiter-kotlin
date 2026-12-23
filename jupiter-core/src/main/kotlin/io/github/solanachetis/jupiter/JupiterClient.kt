package io.github.solanachetis.jupiter

import io.github.solanachetis.jupiter.models.*
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.Closeable

/**
 * Unofficial Kotlin client for Jupiter Swap v2 (formerly Ultra), Swap v1, Price v3, and Tokens v2 APIs.
 *
 * Works on JVM 17+ backends and Android (API 26+).
 */
class JupiterClient(
    val baseUrl: String = JupiterConstants.API_BASE_URL,
    private val apiKey: String? = null,
    private val transport: JupiterHttpTransport = KtorJupiterHttpTransport()
) : Closeable {

    private val normalizedBaseUrl = baseUrl.trimEnd('/')
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }

    init {
        require(normalizedBaseUrl.startsWith("https://") || normalizedBaseUrl.startsWith("http://")) {
            "baseUrl must start with https:// or http://"
        }
    }

    // -------------------------------------------------------------------------
    // Managed swaps: Swap API v2 (/swap/v2/order, /execute), which replaced Ultra v1.
    // Shield and Holdings are still served on /ultra/v1.
    // -------------------------------------------------------------------------

    /**
     * Fetches a swap quote and (when [UltraOrderRequest.taker] is provided) a ready-to-sign
     * Base64 versioned transaction via `GET /swap/v2/order`.
     *
     * Throws [JupiterApiException] if the order is for other mints, another amount or another taker
     * than requested, or if it holds a transaction without saying which taker it is for. The transaction bytes themselves are not decoded.
     */
    suspend fun getUltraOrder(request: UltraOrderRequest): UltraOrderResponse {
        val params = buildList {
            add("inputMint" to request.inputMint)
            add("outputMint" to request.outputMint)
            add("amount" to request.amount)
            request.taker?.let { add("taker" to it) }
            request.referralAccount?.let { add("referralAccount" to it) }
            request.referralFeeBps?.let { add("referralFee" to it.toString()) }
            if (request.excludeRouters.isNotEmpty()) {
                add("excludeRouters" to request.excludeRouters.joinToString(","))
            }
            if (request.excludeDexes.isNotEmpty()) {
                add("excludeDexes" to request.excludeDexes.joinToString(","))
            }
            request.payer?.let { add("payer" to it) }
        }
        val endpoint = "/swap/v2/order"
        val url = buildUrl(endpoint, params)
        val rawBody = executeGet(url)
        val parsed = decodeJson<UltraOrderResponse>(rawBody, endpoint)
        if (parsed.errorCode != null && !parsed.errorMessage.isNullOrBlank()) {
            throw JupiterApiException(
                message = "Jupiter order error (${parsed.errorCode}): ${parsed.errorMessage}",
                errorCode = parsed.errorCode
            )
        }
        requireSame(endpoint, "inputMint", request.inputMint.trim(), parsed.inputMint)
        requireSame(endpoint, "outputMint", request.outputMint.trim(), parsed.outputMint)
        requireSameAmount(endpoint, "inAmount", request.amount, parsed.inAmount)
        if (request.taker != null && (parsed.taker != null || parsed.hasSignableTransaction)) {
            requireSame(endpoint, "taker", request.taker.trim(), parsed.taker ?: "nothing")
        }
        return parsed
    }

    /**
     * Submits a wallet-signed Base64 transaction and its [UltraExecuteRequest.requestId]
     * to Jupiter's managed landing engine via `POST /swap/v2/execute`.
     */
    suspend fun executeUltraOrder(request: UltraExecuteRequest): UltraExecuteResponse {
        val url = "$normalizedBaseUrl/swap/v2/execute"
        val body = json.encodeToString(request)
        val rawBody = executePost(url, body)
        return decodeJson(rawBody, "/swap/v2/execute")
    }

    /**
     * Fetches token security warnings (freeze authority, mint authority, unverified, etc.)
     * for one or more mints via `GET /ultra/v1/shield`.
     */
    suspend fun getShield(mints: List<String>): ShieldResponse {
        require(mints.isNotEmpty()) { "mints must not be empty" }
        val validated = mints.map { JupiterValidation.requireSolanaAddress(it, "mint") }.distinct()
        val url = buildUrl("/ultra/v1/shield", listOf("mints" to validated.joinToString(",")))
        val rawBody = executeGet(url)
        return decodeJson(rawBody, "/ultra/v1/shield")
    }

    /**
     * Fetches native SOL and SPL token balances for [walletAddress] via `GET /ultra/v1/holdings/{address}`.
     */
    suspend fun getHoldings(walletAddress: String): HoldingsResponse {
        val validated = JupiterValidation.requireSolanaAddress(walletAddress, "walletAddress")
        val url = "$normalizedBaseUrl/ultra/v1/holdings/$validated"
        val rawBody = executeGet(url)
        return decodeJson(rawBody, "/ultra/v1/holdings")
    }

    // -------------------------------------------------------------------------
    // Swap API v1 (/swap/v1/quote, /swap/v1/swap)
    // -------------------------------------------------------------------------

    /**
     * Fetches a swap route quote via `GET /swap/v1/quote`.
     *
     * Throws [JupiterApiException] if the quote does not match the requested mints, amount,
     * swap mode or slippage.
     */
    suspend fun getSwapQuote(request: SwapQuoteRequest): SwapQuoteResponse {
        val params = buildList {
            add("inputMint" to request.inputMint)
            add("outputMint" to request.outputMint)
            add("amount" to request.amount)
            add("slippageBps" to request.slippageBps.toString())
            add("swapMode" to request.swapMode.apiValue)
            if (request.onlyDirectRoutes) add("onlyDirectRoutes" to "true")
            add("restrictIntermediateTokens" to request.restrictIntermediateTokens.toString())
            request.maxAccounts?.let { add("maxAccounts" to it.toString()) }
            request.platformFeeBps?.let { add("platformFeeBps" to it.toString()) }
            if (request.dexes.isNotEmpty()) add("dexes" to request.dexes.joinToString(","))
            if (request.excludeDexes.isNotEmpty()) add("excludeDexes" to request.excludeDexes.joinToString(","))
        }
        val url = buildUrl("/swap/v1/quote", params)
        val rawBody = executeGet(url)
        val obj = parseJsonObject(rawBody, "/swap/v1/quote")

        val inputMint = obj.requireString("inputMint", "/swap/v1/quote")
        val outputMint = obj.requireString("outputMint", "/swap/v1/quote")
        val inAmount = obj.requireString("inAmount", "/swap/v1/quote")
        val outAmount = obj.requireString("outAmount", "/swap/v1/quote")
        val otherAmountThreshold = obj.requireString("otherAmountThreshold", "/swap/v1/quote")
        val swapMode = obj["swapMode"]?.jsonPrimitive?.contentOrNull ?: request.swapMode.apiValue
        val slippageBps = obj["slippageBps"]?.jsonPrimitive?.intOrNull ?: request.slippageBps
        val priceImpactPct = obj["priceImpactPct"]?.jsonPrimitive?.contentOrNull ?: "0"
        val swapUsdValue = obj["swapUsdValue"]?.jsonPrimitive?.contentOrNull
        val contextSlot = obj["contextSlot"]?.jsonPrimitive?.longOrNull
        val routePlan = obj["routePlan"]?.let { el ->
            json.decodeFromJsonElement<List<RoutePlanStep>>(el)
        }.orEmpty()

        val endpoint = "/swap/v1/quote"
        requireSame(endpoint, "inputMint", request.inputMint.trim(), inputMint)
        requireSame(endpoint, "outputMint", request.outputMint.trim(), outputMint)
        requireSame(endpoint, "swapMode", request.swapMode.apiValue, swapMode)
        requireSame(endpoint, "slippageBps", request.slippageBps.toString(), slippageBps.toString())
        if (request.swapMode == SwapMode.EXACT_IN) {
            requireSameAmount(endpoint, "inAmount", request.amount, inAmount)
        } else {
            requireSameAmount(endpoint, "outAmount", request.amount, outAmount)
        }

        return SwapQuoteResponse(
            inputMint = inputMint,
            outputMint = outputMint,
            inAmount = inAmount,
            outAmount = outAmount,
            otherAmountThreshold = otherAmountThreshold,
            swapMode = swapMode,
            slippageBps = slippageBps,
            priceImpactPct = priceImpactPct,
            swapUsdValue = swapUsdValue,
            contextSlot = contextSlot,
            routePlan = routePlan,
            rawQuote = obj
        )
    }

    /**
     * Builds a serialized Base64 swap transaction ready for wallet signing (`signAndSendTransactions`)
     * via `POST /swap/v1/swap`.
     */
    suspend fun buildSwapTransaction(request: SwapTransactionRequest): SwapTransactionResponse {
        val url = "$normalizedBaseUrl/swap/v1/swap"
        val payload = buildJsonObject {
            put("userPublicKey", request.userPublicKey)
            put("quoteResponse", request.quoteResponse.rawQuote)
            put("wrapAndUnwrapSol", request.wrapAndUnwrapSol)
            put("dynamicComputeUnitLimit", request.dynamicComputeUnitLimit)
            if (request.dynamicSlippage) {
                put("dynamicSlippage", true)
            }
            request.feeAccount?.let { put("feeAccount", it) }
            request.destinationTokenAccount?.let { put("destinationTokenAccount", it) }
            request.prioritizationFeeLamports?.let { put("prioritizationFeeLamports", it) }
        }
        val rawBody = executePost(url, payload.toString())
        val parsed = decodeJson<SwapTransactionResponse>(rawBody, "/swap/v1/swap")
        if (parsed.swapTransaction.isBlank()) {
            throw JupiterApiException("Jupiter /swap/v1/swap returned an empty swapTransaction")
        }
        return parsed
    }

    // -------------------------------------------------------------------------
    // Price API v3 (/price/v3) & Tokens API v2 (/tokens/v2/search)
    // -------------------------------------------------------------------------

    /**
     * Fetches USD prices for up to 50 token mints via `GET /price/v3?ids=...`.
     */
    suspend fun getPrices(mints: List<String>): Map<String, TokenPrice> {
        require(mints.isNotEmpty()) { "mints must not be empty" }
        require(mints.size <= 50) { "Jupiter Price v3 accepts at most 50 mints per request" }
        val validated = mints.map { JupiterValidation.requireSolanaAddress(it, "mint") }.distinct()
        val url = buildUrl("/price/v3", listOf("ids" to validated.joinToString(",")))
        val rawBody = executeGet(url)
        return decodeJson(rawBody, "/price/v3")
    }

    /**
     * Searches tokens by symbol, name, or mint address via `GET /tokens/v2/search?query=...`.
     */
    suspend fun searchTokens(query: String): List<JupiterToken> {
        val trimmed = query.trim()
        require(trimmed.isNotEmpty()) { "Search query must not be blank" }
        val url = buildUrl("/tokens/v2/search", listOf("query" to trimmed))
        val rawBody = executeGet(url)
        return decodeJson(rawBody, "/tokens/v2/search")
    }

    // -------------------------------------------------------------------------
    // Internal HTTP & JSON helpers
    // -------------------------------------------------------------------------

    private fun defaultHeaders(): Map<String, String> = buildMap {
        put("Accept", "application/json")
        if (!apiKey.isNullOrBlank()) {
            put("x-api-key", apiKey)
        }
    }

    private fun buildUrl(path: String, params: List<Pair<String, String>>): String {
        if (params.isEmpty()) return "$normalizedBaseUrl$path"
        val query = params.joinToString("&") { (k, v) ->
            "${JupiterValidation.urlEncode(k)}=${JupiterValidation.urlEncode(v)}"
        }
        return "$normalizedBaseUrl$path?$query"
    }

    private suspend fun executeGet(url: String): String {
        val res = transport.get(url, defaultHeaders())
        return unwrapHttpResult(res, url)
    }

    private suspend fun executePost(url: String, body: String): String {
        val res = transport.postJson(url, body, defaultHeaders())
        return unwrapHttpResult(res, url)
    }

    private fun unwrapHttpResult(result: HttpResult, url: String): String {
        if (!result.isSuccess) {
            val body = runCatching { json.parseToJsonElement(result.body) }.getOrNull() as? JsonObject
            throw JupiterApiException(
                message = "Jupiter API HTTP ${result.statusCode} on $url: ${extractErrorDetail(result.body, body)}",
                httpStatus = result.statusCode,
                errorCode = body.primitive("code")?.intOrNull,
                signature = body.primitive("signature")?.contentOrNull?.takeIf { it.isNotBlank() }
            )
        }
        return result.body
    }

    private fun JsonObject?.primitive(key: String): JsonPrimitive? = this?.get(key) as? JsonPrimitive

    private fun extractErrorDetail(rawBody: String, parsed: JsonObject?): String {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return "Empty error response"
        val msg = parsed.primitive("error")?.contentOrNull
            ?: parsed.primitive("message")?.contentOrNull
            ?: parsed.primitive("errorMessage")?.contentOrNull
        return msg ?: trimmed.take(300)
    }

    private inline fun <reified T> decodeJson(rawBody: String, endpoint: String): T {
        return try {
            json.decodeFromString<T>(rawBody)
        } catch (e: Exception) {
            throw JupiterApiException("Failed to decode Jupiter $endpoint response: ${e.message}", cause = e)
        }
    }

    private fun parseJsonObject(rawBody: String, endpoint: String): JsonObject {
        return try {
            json.parseToJsonElement(rawBody).jsonObject
        } catch (e: Exception) {
            throw JupiterApiException("Malformed JSON object from Jupiter $endpoint: ${e.message}", cause = e)
        }
    }

    private fun JsonObject.requireString(key: String, endpoint: String): String {
        return this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw JupiterApiException("Missing required field '$key' in Jupiter $endpoint response")
    }

    private fun requireSame(endpoint: String, field: String, requested: String, received: String) {
        if (requested != received) {
            throw JupiterApiException("Jupiter $endpoint returned $field=$received but $requested was requested")
        }
    }

    private fun requireSameAmount(endpoint: String, field: String, requested: String, received: String) {
        if (requested.trim().toBigIntegerOrNull() != received.trim().toBigIntegerOrNull()) {
            throw JupiterApiException("Jupiter $endpoint returned $field=$received but $requested was requested")
        }
    }

    override fun close() {
        if (transport is Closeable) {
            transport.close()
        }
    }

    companion object {
        /** Creates a client without an API key: free, with a low rate limit. */
        fun keyless(transport: JupiterHttpTransport = KtorJupiterHttpTransport()): JupiterClient =
            JupiterClient(baseUrl = JupiterConstants.API_BASE_URL, apiKey = null, transport = transport)

        /** Now the same as [keyless]: Jupiter is retiring `lite-api.jup.ag`. */
        @Deprecated("Jupiter is retiring lite-api.jup.ag", ReplaceWith("JupiterClient.keyless(transport)"))
        fun lite(transport: JupiterHttpTransport = KtorJupiterHttpTransport()): JupiterClient = keyless(transport)

        /** Creates a client using an `x-api-key` from the Jupiter Developer Platform. */
        fun pro(apiKey: String, transport: JupiterHttpTransport = KtorJupiterHttpTransport()): JupiterClient {
            require(apiKey.isNotBlank()) { "apiKey must not be blank for Jupiter Pro API" }
            return JupiterClient(baseUrl = JupiterConstants.PRO_BASE_URL, apiKey = apiKey, transport = transport)
        }
    }
}
