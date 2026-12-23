package io.github.solanachetis.jupiter.android

import android.net.Uri
import com.solana.mobilewalletadapter.clientlib.ActivityResultSender
import com.solana.mobilewalletadapter.clientlib.Blockchain
import com.solana.mobilewalletadapter.clientlib.Solana
import io.github.solanachetis.jupiter.JupiterApiException
import io.github.solanachetis.jupiter.JupiterClient
import io.github.solanachetis.jupiter.models.*
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * High-level Android / Solana Seeker swap client combining [JupiterClient] with
 * Mobile Wallet Adapter 2.0 / Seed Vault signing.
 *
 * Supports both:
 * - [swapViaUltra]: Jupiter Swap v2 (formerly Ultra) `/order` + wallet `signTransactions` + `/execute` (managed landing)
 * - [swapViaMwaSend]: Jupiter Swap v1 `/quote` + `/swap` + MWA 2.0 `signAndSendTransactions`
 *
 * Only one swap runs at a time per client: a second call returns [JupiterSwapOutcome.AlreadyInProgress].
 */
class JupiterAndroidClient(
    val jupiter: JupiterClient,
    private val gateway: MwaSwapGateway
) : Closeable {

    private val _state = MutableStateFlow<JupiterSwapState>(JupiterSwapState.Idle)
    val state: StateFlow<JupiterSwapState> = _state.asStateFlow()

    private val swapInProgress = AtomicBoolean(false)

    constructor(
        identityUri: Uri,
        iconUri: Uri,
        identityName: String,
        jupiter: JupiterClient = JupiterClient.keyless(),
        blockchain: Blockchain = Solana.Mainnet
    ) : this(
        jupiter = jupiter,
        gateway = RealMwaSwapGateway(
            identityUri = identityUri,
            iconUri = iconUri,
            identityName = identityName,
            blockchain = blockchain
        )
    )

    /**
     * Swaps through Jupiter Swap v2, formerly Ultra. [JupiterSwapOutcome.Success] means Jupiter reported the swap as
     * successful. If the connection drops after the signed transaction was submitted, the same
     * request is sent again: it never creates a second swap. When no answer settles what happened,
     * the outcome is [JupiterSwapOutcome.Unknown].
     */
    suspend fun swapViaUltra(
        sender: ActivityResultSender,
        request: UltraOrderRequest,
        shieldPolicy: ShieldGuardPolicy = ShieldGuardPolicy.BLOCK_CRITICAL,
        onReviewTransaction: (suspend (SwapReviewContext) -> Boolean)? = null,
        timeoutMs: Long = DEFAULT_WALLET_TIMEOUT_MS
    ): JupiterSwapOutcome = swapViaUltraInternal(
        sender = sender,
        request = request,
        shieldPolicy = shieldPolicy,
        onReviewTransaction = onReviewTransaction,
        timeoutMs = timeoutMs
    )

    internal suspend fun swapViaUltraInternal(
        sender: ActivityResultSender?,
        request: UltraOrderRequest,
        shieldPolicy: ShieldGuardPolicy = ShieldGuardPolicy.BLOCK_CRITICAL,
        onReviewTransaction: (suspend (SwapReviewContext) -> Boolean)? = null,
        timeoutMs: Long = DEFAULT_WALLET_TIMEOUT_MS
    ): JupiterSwapOutcome {
        require(!request.taker.isNullOrBlank()) {
            "UltraOrderRequest.taker is required to execute a swap"
        }

        return runSwap { progress ->
            val shield = checkShield(listOf(request.inputMint, request.outputMint), shieldPolicy)
            shield.blockedOutcome?.let { return@runSwap idle(it) }

            _state.value = JupiterSwapState.FetchingOrder
            val order = jupiter.getUltraOrder(request)

            val txBase64 = order.transaction
            if (txBase64.isNullOrBlank()) {
                return@runSwap fail("Jupiter /swap/v2/order returned no transaction to sign")
            }
            val unsignedBytes = decodeTransaction(txBase64)
                ?: return@runSwap fail("Jupiter returned invalid Base64 transaction bytes")

            val approved = review(
                onReviewTransaction,
                SwapReviewContext(
                    inputMint = order.inputMint,
                    outputMint = order.outputMint,
                    inAmount = order.inAmount,
                    outAmount = order.outAmount,
                    unsignedTransactionBase64 = txBase64,
                    shieldWarnings = shield.warnings,
                    otherAmountThreshold = order.otherAmountThreshold,
                    swapMode = order.swapMode,
                    slippageBps = order.slippageBps,
                    priceImpactPct = order.priceImpactPct,
                    feeBps = order.feeBps,
                    feeMint = order.feeMint,
                    signatureFeeLamports = order.signatureFeeLamports,
                    prioritizationFeeLamports = order.prioritizationFeeLamports,
                    rentFeeLamports = order.rentFeeLamports,
                    gasless = order.gasless
                )
            )
            if (!approved) return@runSwap idle(JupiterSwapOutcome.RejectedInReview)

            _state.value = JupiterSwapState.AwaitingWalletSignature
            // Nothing is broadcast until /execute, so a timeout here is a plain cancellation.
            val signResult = try {
                withTimeout(timeoutMs) { gateway.signTransaction(sender, unsignedBytes) }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                return@runSwap idle(JupiterSwapOutcome.Cancelled("Wallet signing timed out after ${timeoutMs}ms"))
            }

            val signedBytes = when (signResult) {
                is MwaSignResult.Signed -> signResult.signedTransactionBytes
                is MwaSignResult.NoWalletFound ->
                    return@runSwap idle(JupiterSwapOutcome.NoWalletFound(signResult.message))
                is MwaSignResult.Cancelled ->
                    return@runSwap idle(JupiterSwapOutcome.Cancelled(signResult.reason))
                is MwaSignResult.Failed -> return@runSwap fail(signResult.reason, signResult.cause)
            }

            _state.value = JupiterSwapState.Executing
            progress.mayHaveBeenSent = true
            executeUntilFinal(
                order,
                UltraExecuteRequest(
                    signedTransaction = Base64.getEncoder().encodeToString(signedBytes),
                    requestId = order.requestId
                )
            )
        }
    }

    /**
     * Submits the signed order and, when the answer is lost or inconclusive, repeats the exact same
     * request. It carries the same signature, so it can never swap twice on-chain.
     *
     * A failure is final only if the chain itself reported it, or if Jupiter refused the very first
     * request. A refusal of a repeated request says nothing about the first one.
     */
    private suspend fun executeUntilFinal(
        order: UltraOrderResponse,
        request: UltraExecuteRequest
    ): JupiterSwapOutcome {
        var lastProblem = "no answer from Jupiter"
        var signature: String? = null

        val final = withTimeoutOrNull(EXECUTE_STATUS_WINDOW_MS) {
            var result: JupiterSwapOutcome? = null
            var firstAttempt = true
            while (result == null) {
                try {
                    val exec = jupiter.executeUltraOrder(request)
                    signature = exec.signature?.takeIf { it.isNotBlank() } ?: signature
                    if (exec.isSuccess) {
                        val landed = exec.signature.orEmpty()
                        _state.value = JupiterSwapState.Completed(landed)
                        result = JupiterSwapOutcome.Success(
                            signature = landed,
                            inAmount = exec.totalInputAmount ?: exec.inputAmountResult ?: order.inAmount,
                            outAmount = exec.totalOutputAmount ?: exec.outputAmountResult ?: order.outAmount,
                            executeResponse = exec
                        )
                    } else if (isFinalFailure(exec.code, firstAttempt)) {
                        // Jupiter may send a code without a status, for example for an expired order.
                        result = fail(
                            exec.error ?: "Jupiter execution failed (status=${exec.status}, code=${exec.code})"
                        )
                    } else {
                        lastProblem = "inconclusive status '${exec.status}' (code=${exec.code})"
                    }
                } catch (e: JupiterApiException) {
                    signature = e.signature ?: signature
                    if (e.isFinalFailure(firstAttempt)) {
                        result = fail(e.message ?: "Jupiter refused the transaction", e)
                    } else {
                        lastProblem = e.message ?: lastProblem
                    }
                } catch (e: IOException) {
                    lastProblem = e.message ?: lastProblem
                }
                firstAttempt = false
                if (result == null) delay(EXECUTE_RETRY_DELAY_MS)
            }
            result
        }

        return final ?: unknown("Could not confirm the swap: $lastProblem", signature)
    }

    private fun isFinalFailure(code: Int?, firstAttempt: Boolean): Boolean =
        JupiterExecuteCodes.failedOnChain(code) || (firstAttempt && JupiterExecuteCodes.refused(code))

    private fun JupiterApiException.isFinalFailure(firstAttempt: Boolean): Boolean =
        if (errorCode != null) {
            isFinalFailure(errorCode, firstAttempt)
        } else {
            firstAttempt && httpStatus in REFUSAL_HTTP_STATUSES
        }

    /**
     * Swaps through Swap v1, letting the wallet sign and broadcast the transaction.
     *
     * Returns [JupiterSwapOutcome.Submitted], not `Success`: the wallet only reports that it sent the
     * transaction. Confirm the signature with your RPC before treating the swap as done.
     */
    suspend fun swapViaMwaSend(
        sender: ActivityResultSender,
        quoteRequest: SwapQuoteRequest,
        userPublicKey: String,
        shieldPolicy: ShieldGuardPolicy = ShieldGuardPolicy.BLOCK_CRITICAL,
        onReviewTransaction: (suspend (SwapReviewContext) -> Boolean)? = null,
        timeoutMs: Long = DEFAULT_WALLET_TIMEOUT_MS
    ): JupiterSwapOutcome = swapViaMwaSendInternal(
        sender = sender,
        quoteRequest = quoteRequest,
        userPublicKey = userPublicKey,
        shieldPolicy = shieldPolicy,
        onReviewTransaction = onReviewTransaction,
        timeoutMs = timeoutMs
    )

    internal suspend fun swapViaMwaSendInternal(
        sender: ActivityResultSender?,
        quoteRequest: SwapQuoteRequest,
        userPublicKey: String,
        shieldPolicy: ShieldGuardPolicy = ShieldGuardPolicy.BLOCK_CRITICAL,
        onReviewTransaction: (suspend (SwapReviewContext) -> Boolean)? = null,
        timeoutMs: Long = DEFAULT_WALLET_TIMEOUT_MS
    ): JupiterSwapOutcome = runSwap { progress ->
        val shield = checkShield(listOf(quoteRequest.inputMint, quoteRequest.outputMint), shieldPolicy)
        shield.blockedOutcome?.let { return@runSwap idle(it) }

        _state.value = JupiterSwapState.FetchingOrder
        val quote = jupiter.getSwapQuote(quoteRequest)
        val swapTx = jupiter.buildSwapTransaction(
            SwapTransactionRequest(userPublicKey = userPublicKey, quoteResponse = quote)
        )
        val unsignedBytes = decodeTransaction(swapTx.swapTransaction)
            ?: return@runSwap fail("Jupiter returned invalid Base64 swapTransaction")

        val approved = review(
            onReviewTransaction,
            SwapReviewContext(
                inputMint = quote.inputMint,
                outputMint = quote.outputMint,
                inAmount = quote.inAmount,
                outAmount = quote.outAmount,
                unsignedTransactionBase64 = swapTx.swapTransaction,
                shieldWarnings = shield.warnings,
                otherAmountThreshold = quote.otherAmountThreshold,
                swapMode = quote.swapMode,
                slippageBps = quote.slippageBps,
                priceImpactPct = quote.priceImpactPct,
                feeBps = quoteRequest.platformFeeBps,
                prioritizationFeeLamports = swapTx.prioritizationFeeLamports
            )
        )
        if (!approved) return@runSwap idle(JupiterSwapOutcome.RejectedInReview)

        _state.value = JupiterSwapState.AwaitingWalletSignature
        progress.mayHaveBeenSent = true
        val sendResult = try {
            withTimeout(timeoutMs) { gateway.signAndSendTransaction(sender, unsignedBytes) }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            // The wallet may already have broadcast the transaction, or still be able to.
            return@runSwap unknown("The wallet did not answer within ${timeoutMs}ms")
        }

        when (sendResult) {
            is MwaSendResult.Sent -> {
                _state.value = JupiterSwapState.Submitted(sendResult.signatureBase58)
                JupiterSwapOutcome.Submitted(
                    signature = sendResult.signatureBase58,
                    inAmount = quote.inAmount,
                    outAmount = quote.outAmount
                )
            }
            is MwaSendResult.NoWalletFound -> idle(JupiterSwapOutcome.NoWalletFound(sendResult.message))
            is MwaSendResult.Cancelled -> idle(JupiterSwapOutcome.Cancelled(sendResult.reason))
            is MwaSendResult.Failed -> fail(sendResult.reason, sendResult.cause)
            is MwaSendResult.Unknown -> unknown(sendResult.reason)
        }
    }

    private class SwapProgress {
        /** Once true, an interruption can no longer be reported as "nothing happened". */
        var mayHaveBeenSent = false
    }

    private class ShieldCheck(
        val blockedOutcome: JupiterSwapOutcome.BlockedByShield?,
        val warnings: Map<String, List<ShieldWarning>>
    )

    private suspend fun checkShield(mints: List<String>, policy: ShieldGuardPolicy): ShieldCheck {
        if (policy == ShieldGuardPolicy.NONE) return ShieldCheck(blockedOutcome = null, warnings = emptyMap())

        _state.value = JupiterSwapState.CheckingShield
        val shield = jupiter.getShield(mints)
        val unchecked = mints.map { it.trim() }.filterNot { shield.isChecked(it) }.toSet()
        val risky = mints.map { it.trim() }.any { mint ->
            if (policy == ShieldGuardPolicy.BLOCK_WARNINGS_AND_CRITICAL) {
                shield.warningsFor(mint).any { it.isWarningOrHigher && !it.isExpectedFor(mint) }
            } else {
                shield.hasCriticalWarnings(mint)
            }
        }
        val blocked = if (risky || unchecked.isNotEmpty()) {
            JupiterSwapOutcome.BlockedByShield(shield.warnings, unchecked)
        } else {
            null
        }
        return ShieldCheck(blocked, shield.warnings)
    }

    private suspend fun review(
        hook: (suspend (SwapReviewContext) -> Boolean)?,
        context: SwapReviewContext
    ): Boolean {
        if (hook == null) return true
        _state.value = JupiterSwapState.AwaitingReview
        return hook(context)
    }

    private fun decodeTransaction(base64: String): ByteArray? =
        runCatching { Base64.getDecoder().decode(base64) }.getOrNull()?.takeIf { it.isNotEmpty() }

    private suspend fun runSwap(block: suspend (SwapProgress) -> JupiterSwapOutcome): JupiterSwapOutcome {
        if (!swapInProgress.compareAndSet(false, true)) return JupiterSwapOutcome.AlreadyInProgress
        val progress = SwapProgress()
        return try {
            block(progress)
        } catch (e: JupiterApiException) {
            failOrUnknown(progress, e.message ?: "Jupiter API error", e)
        } catch (e: IOException) {
            failOrUnknown(progress, e.message ?: "Network error", e)
        } catch (e: Throwable) {
            // Includes external coroutine cancellation (e.g. screen closed): never stay stuck mid-swap.
            if (progress.mayHaveBeenSent) {
                unknown("The swap was interrupted after it may have been sent")
            } else {
                _state.value = JupiterSwapState.Idle
            }
            throw e
        } finally {
            swapInProgress.set(false)
        }
    }

    private fun failOrUnknown(progress: SwapProgress, reason: String, cause: Throwable): JupiterSwapOutcome =
        if (progress.mayHaveBeenSent) unknown(reason) else fail(reason, cause)

    private fun idle(outcome: JupiterSwapOutcome): JupiterSwapOutcome {
        _state.value = JupiterSwapState.Idle
        return outcome
    }

    private fun fail(reason: String, cause: Throwable? = null): JupiterSwapOutcome.Failure {
        _state.value = JupiterSwapState.Error(reason)
        return JupiterSwapOutcome.Failure(reason, cause)
    }

    private fun unknown(reason: String, signature: String? = null): JupiterSwapOutcome.Unknown {
        _state.value = JupiterSwapState.Unknown(reason, signature)
        return JupiterSwapOutcome.Unknown(reason, signature)
    }

    /** Returns to [JupiterSwapState.Idle]. Ignored while a swap is running. */
    fun resetState() {
        if (!swapInProgress.get()) _state.value = JupiterSwapState.Idle
    }

    override fun close() {
        jupiter.close()
    }

    companion object {
        const val DEFAULT_WALLET_TIMEOUT_MS = 60_000L

        /** Longer than a transaction stays valid, so a swap that can still land has time to be reported. */
        internal const val EXECUTE_STATUS_WINDOW_MS = 100_000L
        internal const val EXECUTE_RETRY_DELAY_MS = 2_000L

        /** Without a Jupiter code, only these answers prove that the first request was not accepted. */
        private val REFUSAL_HTTP_STATUSES = setOf<Int?>(400, 401, 403, 404, 413, 422)
    }
}
