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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.util.Base64

/**
 * High-level Android / Solana Seeker swap client combining [JupiterClient] with
 * Mobile Wallet Adapter 2.0 / Seed Vault signing.
 *
 * Supports both:
 * - [swapViaUltra]: Jupiter Ultra `/order` + wallet `signTransactions` + `/execute` (managed landing)
 * - [swapViaMwaSend]: Jupiter Swap v1 `/quote` + `/swap` + MWA 2.0 `signAndSendTransactions`
 */
class JupiterAndroidClient(
    val jupiter: JupiterClient,
    private val gateway: MwaSwapGateway
) : Closeable {

    private val _state = MutableStateFlow<JupiterSwapState>(JupiterSwapState.Idle)
    val state: StateFlow<JupiterSwapState> = _state.asStateFlow()

    constructor(
        identityUri: Uri,
        iconUri: Uri,
        identityName: String,
        jupiter: JupiterClient = JupiterClient.lite(),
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

        return runWithStateSafety {
            val shield = checkShieldIfEnabled(
                mints = listOf(request.inputMint, request.outputMint),
                policy = shieldPolicy
            )
            if (shield.blocked) {
                _state.value = JupiterSwapState.Idle
                return@runWithStateSafety JupiterSwapOutcome.BlockedByShield(shield.warnings)
            }

            _state.value = JupiterSwapState.FetchingOrder
            val order = jupiter.getUltraOrder(request)

            val txBase64 = order.transaction
            if (txBase64.isNullOrBlank()) {
                return@runWithStateSafety fail("Jupiter /ultra/v1/order returned no transaction to sign")
            }

            val unsignedBytes = runCatching { Base64.getDecoder().decode(txBase64) }.getOrNull()
                ?: return@runWithStateSafety fail("Jupiter returned invalid Base64 transaction bytes")

            if (onReviewTransaction != null) {
                _state.value = JupiterSwapState.AwaitingReview
                val approved = onReviewTransaction(
                    SwapReviewContext(
                        inputMint = order.inputMint,
                        outputMint = order.outputMint,
                        inAmount = order.inAmount,
                        outAmount = order.outAmount,
                        unsignedTransactionBase64 = txBase64,
                        shieldWarnings = shield.warnings
                    )
                )
                if (!approved) {
                    _state.value = JupiterSwapState.Idle
                    return@runWithStateSafety JupiterSwapOutcome.RejectedInReview
                }
            }

            _state.value = JupiterSwapState.AwaitingWalletSignature
            val signResult = try {
                withTimeout(timeoutMs) {
                    gateway.signTransaction(sender, unsignedBytes)
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                _state.value = JupiterSwapState.Idle
                return@runWithStateSafety JupiterSwapOutcome.Cancelled("Wallet signing timed out after ${timeoutMs}ms")
            }

            val signedBytes = when (signResult) {
                is MwaSignResult.Signed -> signResult.signedTransactionBytes
                is MwaSignResult.NoWalletFound -> {
                    _state.value = JupiterSwapState.Idle
                    return@runWithStateSafety JupiterSwapOutcome.NoWalletFound(signResult.message)
                }
                is MwaSignResult.Cancelled -> {
                    _state.value = JupiterSwapState.Idle
                    return@runWithStateSafety JupiterSwapOutcome.Cancelled(signResult.reason)
                }
                is MwaSignResult.Failed -> return@runWithStateSafety fail(signResult.reason, signResult.cause)
            }

            _state.value = JupiterSwapState.Executing
            val signedBase64 = Base64.getEncoder().encodeToString(signedBytes)
            val exec = jupiter.executeUltraOrder(
                UltraExecuteRequest(
                    signedTransaction = signedBase64,
                    requestId = order.requestId
                )
            )

            val signature = exec.signature
            if (!exec.isSuccess || signature.isNullOrBlank()) {
                val reason = exec.error ?: "Jupiter Ultra execution failed (status=${exec.status}, code=${exec.code})"
                return@runWithStateSafety fail(reason)
            }

            _state.value = JupiterSwapState.Completed(signature)
            JupiterSwapOutcome.Success(
                signature = signature,
                inAmount = exec.inputAmountResult ?: order.inAmount,
                outAmount = exec.outputAmountResult ?: order.outAmount,
                executeResponse = exec
            )
        }
    }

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
    ): JupiterSwapOutcome {
        return runWithStateSafety {
            val shield = checkShieldIfEnabled(
                mints = listOf(quoteRequest.inputMint, quoteRequest.outputMint),
                policy = shieldPolicy
            )
            if (shield.blocked) {
                _state.value = JupiterSwapState.Idle
                return@runWithStateSafety JupiterSwapOutcome.BlockedByShield(shield.warnings)
            }

            _state.value = JupiterSwapState.FetchingOrder
            val quote = jupiter.getSwapQuote(quoteRequest)
            val swapTx = jupiter.buildSwapTransaction(
                SwapTransactionRequest(
                    userPublicKey = userPublicKey,
                    quoteResponse = quote
                )
            )

            val unsignedBytes = runCatching { Base64.getDecoder().decode(swapTx.swapTransaction) }.getOrNull()
                ?: return@runWithStateSafety fail("Jupiter returned invalid Base64 swapTransaction")

            if (onReviewTransaction != null) {
                _state.value = JupiterSwapState.AwaitingReview
                val approved = onReviewTransaction(
                    SwapReviewContext(
                        inputMint = quote.inputMint,
                        outputMint = quote.outputMint,
                        inAmount = quote.inAmount,
                        outAmount = quote.outAmount,
                        unsignedTransactionBase64 = swapTx.swapTransaction,
                        shieldWarnings = shield.warnings
                    )
                )
                if (!approved) {
                    _state.value = JupiterSwapState.Idle
                    return@runWithStateSafety JupiterSwapOutcome.RejectedInReview
                }
            }

            _state.value = JupiterSwapState.AwaitingWalletSignature
            val sendResult = try {
                withTimeout(timeoutMs) {
                    gateway.signAndSendTransaction(sender, unsignedBytes)
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                _state.value = JupiterSwapState.Idle
                return@runWithStateSafety JupiterSwapOutcome.Cancelled("Wallet sign-and-send timed out after ${timeoutMs}ms")
            }

            when (sendResult) {
                is MwaSendResult.Sent -> {
                    _state.value = JupiterSwapState.Completed(sendResult.signatureBase58)
                    JupiterSwapOutcome.Success(
                        signature = sendResult.signatureBase58,
                        inAmount = quote.inAmount,
                        outAmount = quote.outAmount
                    )
                }
                is MwaSendResult.NoWalletFound -> {
                    _state.value = JupiterSwapState.Idle
                    JupiterSwapOutcome.NoWalletFound(sendResult.message)
                }
                is MwaSendResult.Cancelled -> {
                    _state.value = JupiterSwapState.Idle
                    JupiterSwapOutcome.Cancelled(sendResult.reason)
                }
                is MwaSendResult.Failed -> fail(sendResult.reason, sendResult.cause)
            }
        }
    }

    private data class ShieldCheck(
        val blocked: Boolean,
        val warnings: Map<String, List<ShieldWarning>>
    )

    private suspend fun checkShieldIfEnabled(
        mints: List<String>,
        policy: ShieldGuardPolicy
    ): ShieldCheck {
        if (policy == ShieldGuardPolicy.NONE) {
            return ShieldCheck(blocked = false, warnings = emptyMap())
        }
        _state.value = JupiterSwapState.CheckingShield
        val shield = jupiter.getShield(mints)
        val blocked = when (policy) {
            ShieldGuardPolicy.NONE -> false
            ShieldGuardPolicy.BLOCK_CRITICAL -> mints.any { shield.hasCriticalWarnings(it) }
            ShieldGuardPolicy.BLOCK_WARNINGS_AND_CRITICAL -> mints.any { shield.hasWarningsOrHigher(it) }
        }
        return ShieldCheck(blocked = blocked, warnings = shield.warnings)
    }

    private suspend inline fun runWithStateSafety(block: () -> JupiterSwapOutcome): JupiterSwapOutcome {
        return try {
            block()
        } catch (e: JupiterApiException) {
            fail(e.message ?: "Jupiter API error", e)
        } catch (e: Throwable) {
            // Includes external coroutine cancellation (e.g. screen closed): never stay stuck mid-swap.
            _state.value = JupiterSwapState.Idle
            throw e
        }
    }

    private fun fail(reason: String, cause: Throwable? = null): JupiterSwapOutcome.Failure {
        _state.value = JupiterSwapState.Error(reason)
        return JupiterSwapOutcome.Failure(reason, cause)
    }

    fun resetState() {
        _state.value = JupiterSwapState.Idle
    }

    override fun close() {
        jupiter.close()
    }

    companion object {
        const val DEFAULT_WALLET_TIMEOUT_MS = 60_000L
    }
}
