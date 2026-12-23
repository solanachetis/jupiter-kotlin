package io.github.solanachetis.jupiter.android

import io.github.solanachetis.jupiter.models.ShieldWarning
import io.github.solanachetis.jupiter.models.SwapMode
import io.github.solanachetis.jupiter.models.UltraExecuteResponse

/**
 * Policy controlling whether [JupiterAndroidClient] checks Jupiter Shield warnings
 * before requesting a wallet signature.
 */
enum class ShieldGuardPolicy {
    /** Do not call `/ultra/v1/shield` before signing. */
    NONE,
    /** Abort the swap if either mint has a `critical` Shield warning, or was not checked by Shield. */
    BLOCK_CRITICAL,
    /**
     * Abort the swap if either mint has a `warning` or `critical` Shield warning, or was not checked.
     * The freeze authority of USDC and USDT is accepted, but still listed for the review.
     */
    BLOCK_WARNINGS_AND_CRITICAL
}

/**
 * Context passed to an optional pre-signature review hook (e.g. a confirmation dialog or `solana-explain`).
 *
 * Amounts and fees are the ones announced by Jupiter. To check what the transaction really does,
 * inspect [unsignedTransactionBase64].
 */
data class SwapReviewContext(
    val inputMint: String,
    val outputMint: String,
    val inAmount: String,
    val outAmount: String,
    val unsignedTransactionBase64: String,
    val shieldWarnings: Map<String, List<ShieldWarning>> = emptyMap(),
    /** Minimum received for `ExactIn` swaps, maximum spent for `ExactOut` swaps. */
    val otherAmountThreshold: String? = null,
    val swapMode: String? = null,
    val slippageBps: Int? = null,
    val priceImpactPct: String? = null,
    val feeBps: Int? = null,
    val feeMint: String? = null,
    /** Network fees are `null` when Jupiter does not announce them for this kind of swap. */
    val signatureFeeLamports: Long? = null,
    val prioritizationFeeLamports: Long? = null,
    val rentFeeLamports: Long? = null,
    val gasless: Boolean = false
) {
    /** Least amount of [outputMint] the user can receive, or `null` if unknown. */
    val minimumOutAmount: String?
        get() = if (swapMode == SwapMode.EXACT_OUT.apiValue) outAmount else otherAmountThreshold
}

/**
 * Outcome of a mobile swap executed through [JupiterAndroidClient].
 */
sealed class JupiterSwapOutcome {
    /** Jupiter reported the swap as successful. Only returned by `swapViaUltra`. */
    data class Success(
        val signature: String,
        val inAmount: String,
        val outAmount: String,
        val executeResponse: UltraExecuteResponse? = null
    ) : JupiterSwapOutcome()

    /**
     * The wallet broadcast the transaction, but it can still fail on-chain. Confirm [signature] with
     * your RPC before treating the swap as done. Amounts are the quoted ones.
     */
    data class Submitted(
        val signature: String,
        val inAmount: String,
        val outAmount: String
    ) : JupiterSwapOutcome()

    /**
     * The swap may or may not have gone through. Do NOT retry automatically and do not tell the user
     * it was cancelled: check [signature] or the wallet's history first, or they could pay twice.
     */
    data class Unknown(val reason: String, val signature: String? = null) : JupiterSwapOutcome()

    /** Another swap is still running on this client. Nothing was done. */
    data object AlreadyInProgress : JupiterSwapOutcome()

    data class BlockedByShield(
        val warnings: Map<String, List<ShieldWarning>>,
        /** Mints Shield returned nothing about. */
        val uncheckedMints: Set<String> = emptySet()
    ) : JupiterSwapOutcome()

    data object RejectedInReview : JupiterSwapOutcome()
    data class NoWalletFound(val message: String) : JupiterSwapOutcome()
    data class Cancelled(val reason: String) : JupiterSwapOutcome()
    data class Failure(val reason: String, val cause: Throwable? = null) : JupiterSwapOutcome()
}

/**
 * Reactive UI state exposed via `StateFlow` for Jetpack Compose / ViewModel integration.
 */
sealed class JupiterSwapState {
    data object Idle : JupiterSwapState()
    data object CheckingShield : JupiterSwapState()
    data object FetchingOrder : JupiterSwapState()
    data object AwaitingReview : JupiterSwapState()
    data object AwaitingWalletSignature : JupiterSwapState()
    data object Executing : JupiterSwapState()
    data class Completed(val signature: String) : JupiterSwapState()
    /** Sent by the wallet, not confirmed on-chain yet. */
    data class Submitted(val signature: String) : JupiterSwapState()
    /** The swap may have gone through: see [JupiterSwapOutcome.Unknown]. */
    data class Unknown(val reason: String, val signature: String? = null) : JupiterSwapState()
    data class Error(val reason: String) : JupiterSwapState()
}
