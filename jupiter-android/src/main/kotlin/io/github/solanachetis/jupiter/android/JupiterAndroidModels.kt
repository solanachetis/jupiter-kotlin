package io.github.solanachetis.jupiter.android

import io.github.solanachetis.jupiter.models.ShieldWarning
import io.github.solanachetis.jupiter.models.UltraExecuteResponse

/**
 * Policy controlling whether [JupiterAndroidClient] checks Jupiter Shield warnings
 * before requesting a wallet signature.
 */
enum class ShieldGuardPolicy {
    /** Do not call `/ultra/v1/shield` before signing. */
    NONE,
    /** Abort the swap if either input or output mint has a `critical` Shield warning. */
    BLOCK_CRITICAL,
    /** Abort the swap if either input or output mint has a `warning` or `critical` Shield warning. */
    BLOCK_WARNINGS_AND_CRITICAL
}

/**
 * Context passed to an optional pre-signature review hook (e.g. a confirmation dialog or `solana-explain`).
 */
data class SwapReviewContext(
    val inputMint: String,
    val outputMint: String,
    val inAmount: String,
    val outAmount: String,
    val unsignedTransactionBase64: String,
    val shieldWarnings: Map<String, List<ShieldWarning>> = emptyMap()
)

/**
 * Outcome of a mobile swap executed through [JupiterAndroidClient].
 */
sealed class JupiterSwapOutcome {
    data class Success(
        val signature: String,
        val inAmount: String,
        val outAmount: String,
        val executeResponse: UltraExecuteResponse? = null
    ) : JupiterSwapOutcome()

    data class BlockedByShield(
        val warnings: Map<String, List<ShieldWarning>>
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
    data class Error(val reason: String) : JupiterSwapState()
}
