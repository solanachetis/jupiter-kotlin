package io.github.solanachetis.jupiter.android

import android.net.Uri
import com.solana.mobilewalletadapter.clientlib.ActivityResultSender
import com.solana.mobilewalletadapter.clientlib.Blockchain
import com.solana.mobilewalletadapter.clientlib.ConnectionIdentity
import com.solana.mobilewalletadapter.clientlib.MobileWalletAdapter
import com.solana.mobilewalletadapter.clientlib.Solana
import com.solana.mobilewalletadapter.clientlib.TransactionResult
import com.solana.mobilewalletadapter.clientlib.protocol.JsonRpc20Client
import com.solana.mobilewalletadapter.clientlib.protocol.MobileWalletAdapterClient
import com.solana.mobilewalletadapter.common.ProtocolContract
import io.github.solanachetis.jupiter.JupiterValidation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ExecutionException

sealed class MwaSignResult {
    data class Signed(val signedTransactionBytes: ByteArray) : MwaSignResult()
    data class NoWalletFound(val message: String) : MwaSignResult()
    data class Cancelled(val reason: String) : MwaSignResult()
    data class Failed(val reason: String, val cause: Throwable? = null) : MwaSignResult()
}

sealed class MwaSendResult {
    data class Sent(val signatureBase58: String) : MwaSendResult()
    data class NoWalletFound(val message: String) : MwaSendResult()
    data class Cancelled(val reason: String) : MwaSendResult()
    data class Failed(val reason: String, val cause: Throwable? = null) : MwaSendResult()

    /** The wallet received the request, but it is not known whether it broadcast the transaction. */
    data class Unknown(val reason: String, val cause: Throwable? = null) : MwaSendResult()
}

/**
 * The Mobile Wallet Adapter client reports an error answered by the wallet as an [ExecutionException]
 * with the misleading message "Failed establishing local association with wallet". The real answer is
 * its cause.
 */
private fun Throwable?.walletError(): Throwable? {
    var error = this
    while (error is ExecutionException && error.cause != null) error = error.cause
    return error
}

/** Prefers the wallet's own message over the generic one that wraps it. */
private fun describe(message: String, cause: Throwable?, error: Throwable?): String =
    if (error !== cause) error?.message ?: message else message

/** True when the wallet itself answered that the user declined to sign. */
private fun Throwable?.isDeclinedByUser(): Boolean =
    this is JsonRpc20Client.JsonRpc20RemoteException && code == ProtocolContract.ERROR_NOT_SIGNED

private fun isCancellation(message: String, cause: Throwable?): Boolean =
    cause is CancellationException || message.contains("cancel", ignoreCase = true)

/**
 * Classifies a failed `signAndSendTransactions`. Once the wallet has the request, only an explicit
 * refusal from the wallet proves that nothing was sent.
 */
internal fun classifySendFailure(requestSent: Boolean, message: String, cause: Throwable?): MwaSendResult {
    val error = cause.walletError()
    val reason = describe(message, cause, error)
    return when {
        error.isDeclinedByUser() -> MwaSendResult.Cancelled(DECLINED_MESSAGE)
        requestSent && !error.isExplicitRefusal() -> MwaSendResult.Unknown(reason, cause)
        isCancellation(message, error) -> MwaSendResult.Cancelled(reason)
        else -> MwaSendResult.Failed(reason, cause)
    }
}

/** Classifies a failed `signTransactions`. Signing alone never broadcasts anything. */
internal fun classifySignFailure(message: String, cause: Throwable?): MwaSignResult {
    val error = cause.walletError()
    val reason = describe(message, cause, error)
    return when {
        error.isDeclinedByUser() -> MwaSignResult.Cancelled(DECLINED_MESSAGE)
        isCancellation(message, error) -> MwaSignResult.Cancelled(reason)
        else -> MwaSignResult.Failed(reason, cause)
    }
}

private const val DECLINED_MESSAGE = "The user declined in the wallet"

private fun Throwable?.isExplicitRefusal(): Boolean =
    this is MobileWalletAdapterClient.InvalidPayloadsException ||
        (this is JsonRpc20Client.JsonRpc20RemoteException && code in EXPLICIT_REFUSAL_CODES)

private val EXPLICIT_REFUSAL_CODES = setOf(
    ProtocolContract.ERROR_AUTHORIZATION_FAILED,
    ProtocolContract.ERROR_INVALID_PAYLOADS,
    ProtocolContract.ERROR_NOT_SIGNED,
    ProtocolContract.ERROR_TOO_MANY_PAYLOADS
)

/**
 * Testable abstraction over Mobile Wallet Adapter 2.0 transaction signing & broadcasting.
 */
interface MwaSwapGateway {
    /**
     * Signs [unsignedTxBytes] without broadcasting (required by Jupiter Swap v2 `/execute`).
     */
    suspend fun signTransaction(
        sender: ActivityResultSender?,
        unsignedTxBytes: ByteArray
    ): MwaSignResult

    /**
     * Signs and broadcasts [unsignedTxBytes] atomically via MWA 2.0 `signAndSendTransactions`
     * (recommended for Jupiter Swap v1 `/swap`).
     */
    suspend fun signAndSendTransaction(
        sender: ActivityResultSender?,
        unsignedTxBytes: ByteArray
    ): MwaSendResult
}

/**
 * Production MWA 2.0 swap gateway backed by `com.solanamobile:mobile-wallet-adapter-clientlib-ktx`.
 */
class RealMwaSwapGateway(
    identityUri: Uri,
    iconUri: Uri,
    identityName: String,
    blockchain: Blockchain = Solana.Mainnet
) : MwaSwapGateway {

    private val adapter = MobileWalletAdapter(
        connectionIdentity = ConnectionIdentity(
            identityUri = identityUri,
            iconUri = iconUri,
            identityName = identityName
        )
    ).apply {
        this.blockchain = blockchain
    }

    @Suppress("DEPRECATION")
    override suspend fun signTransaction(
        sender: ActivityResultSender?,
        unsignedTxBytes: ByteArray
    ): MwaSignResult {
        val activitySender = sender
            ?: return MwaSignResult.Failed("ActivityResultSender is required for RealMwaSwapGateway")

        return try {
            val result = adapter.transact(activitySender) {
                signTransactions(arrayOf(unsignedTxBytes))
            }
            when (result) {
                is TransactionResult.Success -> {
                    val signed = result.payload.signedPayloads.firstOrNull()
                        ?: return MwaSignResult.Failed("Wallet returned no signed transaction payload")
                    MwaSignResult.Signed(signed)
                }
                is TransactionResult.NoWalletFound -> MwaSignResult.NoWalletFound(result.message)
                is TransactionResult.Failure -> classifySignFailure(result.message, result.e)
            }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            MwaSignResult.Cancelled(e.message ?: "Wallet signing cancelled by user")
        } catch (e: Exception) {
            MwaSignResult.Failed(e.message ?: "Unexpected MWA signing error", e)
        }
    }

    override suspend fun signAndSendTransaction(
        sender: ActivityResultSender?,
        unsignedTxBytes: ByteArray
    ): MwaSendResult {
        val activitySender = sender
            ?: return MwaSendResult.Failed("ActivityResultSender is required for RealMwaSwapGateway")

        var requestSent = false
        return try {
            val result = adapter.transact(activitySender) {
                requestSent = true
                signAndSendTransactions(arrayOf(unsignedTxBytes))
            }
            when (result) {
                is TransactionResult.Success -> {
                    val sigBytes = result.payload.signatures.firstOrNull()
                        ?: return MwaSendResult.Unknown("Wallet returned no transaction signature")
                    MwaSendResult.Sent(JupiterValidation.encodeBase58(sigBytes))
                }
                is TransactionResult.NoWalletFound -> MwaSendResult.NoWalletFound(result.message)
                is TransactionResult.Failure -> classifySendFailure(requestSent, result.message, result.e)
            }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            classifySendFailure(requestSent, e.message ?: "Wallet transaction cancelled by user", e)
        } catch (e: Exception) {
            classifySendFailure(requestSent, e.message ?: "Unexpected MWA sign-and-send error", e)
        }
    }
}
