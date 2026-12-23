package io.github.solanachetis.jupiter.models

import io.github.solanachetis.jupiter.JupiterValidation
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

enum class SwapMode(val apiValue: String) {
    EXACT_IN("ExactIn"),
    EXACT_OUT("ExactOut")
}

/**
 * Request parameters for `GET /swap/v1/quote`.
 */
data class SwapQuoteRequest(
    val inputMint: String,
    val outputMint: String,
    val amount: String,
    val slippageBps: Int = 50,
    val swapMode: SwapMode = SwapMode.EXACT_IN,
    val onlyDirectRoutes: Boolean = false,
    val restrictIntermediateTokens: Boolean = true,
    val maxAccounts: Int? = null,
    val platformFeeBps: Int? = null,
    val dexes: List<String> = emptyList(),
    val excludeDexes: List<String> = emptyList()
) {
    constructor(
        inputMint: String,
        outputMint: String,
        amount: Long,
        slippageBps: Int = 50
    ) : this(
        inputMint = inputMint,
        outputMint = outputMint,
        amount = amount.toString(),
        slippageBps = slippageBps
    )

    init {
        JupiterValidation.requireSolanaAddress(inputMint, "inputMint")
        JupiterValidation.requireSolanaAddress(outputMint, "outputMint")
        require(inputMint != outputMint) { "inputMint and outputMint must be different" }
        JupiterValidation.requirePositiveAtomicAmount(amount, "amount")
        JupiterValidation.requireSlippageBps(slippageBps)
        platformFeeBps?.let { require(it in 0..10_000) { "platformFeeBps must be in 0..10000" } }
        maxAccounts?.let { require(it in 1..64) { "maxAccounts must be in 1..64" } }
    }
}

/**
 * Parsed quote from `GET /swap/v1/quote`.
 *
 * Retains [rawQuote] verbatim so `POST /swap/v1/swap` forwards all fields without loss.
 */
data class SwapQuoteResponse(
    val inputMint: String,
    val outputMint: String,
    val inAmount: String,
    val outAmount: String,
    val otherAmountThreshold: String,
    val swapMode: String,
    val slippageBps: Int,
    val priceImpactPct: String,
    val swapUsdValue: String? = null,
    val contextSlot: Long? = null,
    val routePlan: List<RoutePlanStep> = emptyList(),
    val rawQuote: JsonObject
)

/**
 * Request parameters for `POST /swap/v1/swap`.
 */
data class SwapTransactionRequest(
    val userPublicKey: String,
    val quoteResponse: SwapQuoteResponse,
    val wrapAndUnwrapSol: Boolean = true,
    val dynamicComputeUnitLimit: Boolean = true,
    val dynamicSlippage: Boolean = false,
    val feeAccount: String? = null,
    val destinationTokenAccount: String? = null,
    val prioritizationFeeLamports: Long? = null
) {
    init {
        JupiterValidation.requireSolanaAddress(userPublicKey, "userPublicKey")
        feeAccount?.let { JupiterValidation.requireSolanaAddress(it, "feeAccount") }
        destinationTokenAccount?.let { JupiterValidation.requireSolanaAddress(it, "destinationTokenAccount") }
        prioritizationFeeLamports?.let { require(it >= 0L) { "prioritizationFeeLamports must be >= 0" } }
    }
}

/**
 * Response from `POST /swap/v1/swap`.
 */
@Serializable
data class SwapTransactionResponse(
    val swapTransaction: String,
    val lastValidBlockHeight: Long = 0L,
    val prioritizationFeeLamports: Long? = null,
    val computeUnitLimit: Int? = null
)
