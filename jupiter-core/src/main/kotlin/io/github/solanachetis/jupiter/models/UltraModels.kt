package io.github.solanachetis.jupiter.models

import io.github.solanachetis.jupiter.JupiterConstants
import io.github.solanachetis.jupiter.JupiterValidation
import kotlinx.serialization.Serializable

/**
 * Request parameters for `GET /swap/v2/order`.
 *
 * Omit [taker] to fetch a quote only (`transaction` will be `null`).
 * Provide [taker] to receive a ready-to-sign Base64 versioned transaction.
 */
data class UltraOrderRequest(
    val inputMint: String,
    val outputMint: String,
    val amount: String,
    val taker: String? = null,
    val referralAccount: String? = null,
    val referralFeeBps: Int? = null,
    val excludeRouters: List<String> = emptyList(),
    val excludeDexes: List<String> = emptyList(),
    val payer: String? = null
) {
    constructor(
        inputMint: String,
        outputMint: String,
        amount: Long,
        taker: String? = null
    ) : this(
        inputMint = inputMint,
        outputMint = outputMint,
        amount = amount.toString(),
        taker = taker
    )

    init {
        JupiterValidation.requireSolanaAddress(inputMint, "inputMint")
        JupiterValidation.requireSolanaAddress(outputMint, "outputMint")
        require(inputMint != outputMint) { "inputMint and outputMint must be different" }
        JupiterValidation.requirePositiveAtomicAmount(amount, "amount")
        taker?.let { JupiterValidation.requireSolanaAddress(it, "taker") }
        referralAccount?.let { JupiterValidation.requireSolanaAddress(it, "referralAccount") }
        payer?.let { JupiterValidation.requireSolanaAddress(it, "payer") }
        referralFeeBps?.let {
            require(it in 50..255) { "Ultra referralFeeBps must be between 50 and 255, got $it" }
        }
    }
}

@Serializable
data class SwapInfo(
    val ammKey: String = "",
    val label: String? = null,
    val inputMint: String = "",
    val outputMint: String = "",
    val inAmount: String = "0",
    val outAmount: String = "0"
)

@Serializable
data class RoutePlanStep(
    val swapInfo: SwapInfo,
    /** Share of the input sent through this step. Fractional on split routes (e.g. 70.82). */
    val percent: Double? = null,
    val bps: Int? = null,
    val usdValue: Double? = null
)

@Serializable
data class PlatformFee(
    val amount: String? = null,
    val feeBps: Int? = null,
    val feeMint: String? = null
)

/**
 * Response from `GET /swap/v2/order`.
 */
@Serializable
data class UltraOrderResponse(
    val mode: String? = null,
    val swapType: String? = null,
    val router: String? = null,
    val requestId: String,
    val inputMint: String,
    val outputMint: String,
    val inAmount: String,
    val outAmount: String,
    val otherAmountThreshold: String? = null,
    val swapMode: String? = null,
    val slippageBps: Int = 0,
    val priceImpactPct: String? = null,
    val priceImpact: Double? = null,
    val inUsdValue: Double? = null,
    val outUsdValue: Double? = null,
    val swapUsdValue: Double? = null,
    val feeMint: String? = null,
    val feeBps: Int? = null,
    val platformFee: PlatformFee? = null,
    val signatureFeeLamports: Long = 0L,
    val prioritizationFeeLamports: Long = 0L,
    val rentFeeLamports: Long = 0L,
    val gasless: Boolean = false,
    val taker: String? = null,
    val transaction: String? = null,
    val routePlan: List<RoutePlanStep> = emptyList(),
    val errorCode: Int? = null,
    val errorMessage: String? = null
) {
    /** True when Jupiter returned a signable Base64 transaction. */
    val hasSignableTransaction: Boolean
        get() = !transaction.isNullOrBlank()
}

@Serializable
data class UltraExecuteRequest(
    val signedTransaction: String,
    val requestId: String
) {
    init {
        require(signedTransaction.isNotBlank()) { "signedTransaction must not be blank" }
        require(requestId.isNotBlank()) { "requestId must not be blank" }
    }
}

/**
 * What the `code` of a failed `/execute` really proves. Before telling users that a swap failed, and that
 * they may try again, be sure that it cannot have gone through: otherwise they could pay twice.
 *
 * See https://developers.jup.ag/docs/swap/order-and-execute.md
 */
object JupiterExecuteCodes {
    /** The transaction reached the chain and failed there (e.g. 6001, slippage exceeded). Always final. */
    fun failedOnChain(code: Int?): Boolean = code != null && code > 0

    /**
     * Jupiter refused the request, so THIS request sent nothing. Final only for the first request of an
     * order: about a repeated one, it says nothing of what the first did.
     *
     * "Failed to land" (-1000, -2000), "unknown" (-1001, -2001) and undocumented codes are left out.
     */
    fun refused(code: Int?): Boolean = code in REFUSALS

    // Missing order, invalid or unsigned transaction, invalid block height, expired, rejected.
    private val REFUSALS = setOf<Int?>(-1, -2, -3, -1002, -1003, -1004, -1005, -2002, -2003, -2004)
}

/**
 * Response from `POST /swap/v2/execute`.
 */
@Serializable
data class UltraExecuteResponse(
    val status: String? = null,
    val signature: String? = null,
    val slot: String? = null,
    val code: Int? = null,
    val error: String? = null,
    /** Amount that went through the route, without a fee taken in the input token. */
    val inputAmountResult: String? = null,
    /** Amount produced by the route, before a fee taken in the output token. */
    val outputAmountResult: String? = null,
    /** What really left the wallet, fees included. */
    val totalInputAmount: String? = null,
    /** What really reached the wallet, after fees. */
    val totalOutputAmount: String? = null
) {
    val isSuccess: Boolean
        get() = status.equals("Success", ignoreCase = true) && !signature.isNullOrBlank()

    /**
     * True when Jupiter answers "Failed". This alone does NOT prove that the swap did not go through:
     * check [code] with [JupiterExecuteCodes] before letting the user try again.
     */
    val isFailed: Boolean
        get() = status.equals("Failed", ignoreCase = true)
}

@Serializable
data class ShieldWarning(
    val type: String,
    val message: String,
    val severity: String = "info"
) {
    val isCritical: Boolean get() = severity.equals("critical", ignoreCase = true)

    /**
     * True for the freeze authority of USDC and USDT. Their issuers can freeze an account, as for any
     * regulated stablecoin, so this warning says nothing unusual about these two exact mints.
     */
    fun isExpectedFor(mint: String): Boolean =
        type == "HAS_FREEZE_AUTHORITY" && !isCritical &&
            (mint == JupiterConstants.USDC_MINT || mint == JupiterConstants.USDT_MINT)

    val isWarningOrHigher: Boolean
        get() = severity.equals("warning", ignoreCase = true) || isCritical
}

/**
 * Response from `GET /ultra/v1/shield?mints=...`.
 */
@Serializable
data class ShieldResponse(
    val warnings: Map<String, List<ShieldWarning>> = emptyMap()
) {
    /** False when Shield returned nothing about [mint], which must not be read as "safe". */
    fun isChecked(mint: String): Boolean = mint in warnings

    fun warningsFor(mint: String): List<ShieldWarning> = warnings[mint].orEmpty()

    fun hasCriticalWarnings(mint: String): Boolean = warningsFor(mint).any { it.isCritical }

    fun hasWarningsOrHigher(mint: String): Boolean = warningsFor(mint).any { it.isWarningOrHigher }
}

@Serializable
data class TokenHolding(
    val account: String,
    val amount: String,
    val uiAmount: Double = 0.0,
    val uiAmountString: String = "0",
    val isFrozen: Boolean = false,
    val isAssociatedTokenAccount: Boolean = false,
    val decimals: Int = 0,
    val programId: String = ""
)

/**
 * Response from `GET /ultra/v1/holdings/{address}`.
 */
@Serializable
data class HoldingsResponse(
    /** Native SOL balance in lamports. */
    val amount: String = "0",
    val uiAmount: Double = 0.0,
    val uiAmountString: String = "0",
    val tokens: Map<String, List<TokenHolding>> = emptyMap()
)
