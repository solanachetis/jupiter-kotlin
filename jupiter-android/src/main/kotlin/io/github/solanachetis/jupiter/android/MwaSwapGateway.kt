package io.github.solanachetis.jupiter.android

import android.net.Uri
import com.solana.mobilewalletadapter.clientlib.ActivityResultSender
import com.solana.mobilewalletadapter.clientlib.Blockchain
import com.solana.mobilewalletadapter.clientlib.ConnectionIdentity
import com.solana.mobilewalletadapter.clientlib.MobileWalletAdapter
import com.solana.mobilewalletadapter.clientlib.Solana
import com.solana.mobilewalletadapter.clientlib.TransactionResult
import io.github.solanachetis.jupiter.JupiterValidation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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
}

/**
 * Testable abstraction over Mobile Wallet Adapter 2.0 transaction signing & broadcasting.
 */
interface MwaSwapGateway {
    /**
     * Signs [unsignedTxBytes] without broadcasting (required by Jupiter Ultra `/execute`).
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
                    val signed = result.successPayload?.signedPayloads?.firstOrNull()
                        ?: return MwaSignResult.Failed("Wallet returned no signed transaction payload")
                    MwaSignResult.Signed(signed)
                }
                is TransactionResult.NoWalletFound -> MwaSignResult.NoWalletFound(result.message)
                is TransactionResult.Failure -> {
                    val msg = result.message
                    if (result.e is java.util.concurrent.CancellationException ||
                        msg.contains("cancel", ignoreCase = true)
                    ) {
                        MwaSignResult.Cancelled(msg)
                    } else {
                        MwaSignResult.Failed(msg, result.e)
                    }
                }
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

        return try {
            val result = adapter.transact(activitySender) {
                signAndSendTransactions(arrayOf(unsignedTxBytes))
            }
            when (result) {
                is TransactionResult.Success -> {
                    val sigBytes = result.successPayload?.signatures?.firstOrNull()
                        ?: return MwaSendResult.Failed("Wallet returned no transaction signature")
                    MwaSendResult.Sent(JupiterValidation.encodeBase58(sigBytes))
                }
                is TransactionResult.NoWalletFound -> MwaSendResult.NoWalletFound(result.message)
                is TransactionResult.Failure -> {
                    val msg = result.message
                    if (result.e is java.util.concurrent.CancellationException ||
                        msg.contains("cancel", ignoreCase = true)
                    ) {
                        MwaSendResult.Cancelled(msg)
                    } else {
                        MwaSendResult.Failed(msg, result.e)
                    }
                }
            }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            MwaSendResult.Cancelled(e.message ?: "Wallet transaction cancelled by user")
        } catch (e: Exception) {
            MwaSendResult.Failed(e.message ?: "Unexpected MWA sign-and-send error", e)
        }
    }
}
