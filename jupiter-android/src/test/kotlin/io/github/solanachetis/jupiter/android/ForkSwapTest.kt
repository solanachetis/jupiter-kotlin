package io.github.solanachetis.jupiter.android

import com.solana.mobilewalletadapter.clientlib.ActivityResultSender
import com.solana.mobilewalletadapter.clientlib.protocol.JsonRpc20Client
import com.solana.mobilewalletadapter.common.ProtocolContract
import io.github.solanachetis.jupiter.JupiterClient
import io.github.solanachetis.jupiter.JupiterConstants
import io.github.solanachetis.jupiter.JupiterValidation
import io.github.solanachetis.jupiter.models.SwapQuoteRequest
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.concurrent.ExecutionException

/**
 * Complete swaps with fake money: real Jupiter quotes and transactions, executed by the real on-chain
 * programs on a local Surfpool copy of mainnet. Only the wallet app is replaced, by [LocalWallet].
 *
 * Opt-in: start Surfpool with `--skip-blockhash-check`, then set `JUPITER_FORK_RPC=http://127.0.0.1:8899`.
 */
@EnabledIfEnvironmentVariable(named = "JUPITER_FORK_RPC", matches = ".+")
class ForkSwapTest {

    private val chain = LocalChain(System.getenv("JUPITER_FORK_RPC"))
    private val swapLamports = 10_000_000L

    // Two on-chain exchanges whose prices come only from accounts that the local copy can load.
    private val request = SwapQuoteRequest(
        inputMint = JupiterConstants.SOL_MINT,
        outputMint = JupiterConstants.USDC_MINT,
        amount = swapLamports.toString(),
        slippageBps = 100,
        onlyDirectRoutes = true,
        dexes = listOf("Whirlpool", "Raydium CLMM")
    )

    /** Stays under Jupiter's rate limit for clients without an API key. */
    @BeforeEach
    fun pace() = Thread.sleep(6_000)

    @Test
    fun `an accepted swap lands and pays at least the guaranteed minimum`() = runBlocking {
        val wallet = LocalWallet(chain).funded()
        var minimum = 0L
        val outcome = client(wallet).swap(wallet) { minimum = it.minimumOutAmount!!.toLong(); true }

        assertTrue(outcome is JupiterSwapOutcome.Submitted, "$outcome")
        val signature = (outcome as JupiterSwapOutcome.Submitted).signature
        assertEquals(wallet.sent.single(), signature)
        assertNull(chain.confirm(signature), "the transaction failed on-chain")
        val received = chain.tokenBalance(wallet.address, JupiterConstants.USDC_MINT)
        assertTrue(minimum > 0 && received >= minimum, "received $received, minimum $minimum")
        assertTrue(chain.lamports(wallet.address) <= FUNDS - swapLamports)
        report("accepted: Submitted, confirmed on-chain, received $received (minimum $minimum) atomic USDC")
    }

    @Test
    fun `a declined swap spends nothing`() = runBlocking {
        val wallet = LocalWallet(chain) { _, _ ->
            val answer = JsonRpc20Client.JsonRpc20RemoteException(ProtocolContract.ERROR_NOT_SIGNED, "declined", null)
            classifySendFailure(true, "Failed establishing local association with wallet", ExecutionException(answer))
        }.funded()

        val outcome = client(wallet).swap(wallet)

        assertTrue(outcome is JupiterSwapOutcome.Cancelled, "$outcome")
        assertNothingSpent(wallet)
        report("declined: Cancelled, nothing spent")
    }

    @Test
    fun `a wallet that sends but never answers is Unknown, and the swap did happen`() = runBlocking {
        val wallet = LocalWallet(chain) { self, tx ->
            self.signAndBroadcast(tx)
            awaitCancellation()
        }.funded()

        val outcome = client(wallet).swap(wallet, timeoutMs = 25_000)

        assertTrue(outcome is JupiterSwapOutcome.Unknown, "$outcome")
        assertNull(chain.confirm(wallet.sent.single()))
        assertTrue(chain.tokenBalance(wallet.address, JupiterConstants.USDC_MINT) > 0)
        report("answer lost: Unknown, and the money had really been swapped")
    }

    @Test
    fun `a double tap swaps only once`() = runBlocking {
        val wallet = LocalWallet(chain) { self, tx -> delay(1_500); MwaSendResult.Sent(self.signAndBroadcast(tx)) }.funded()
        val client = client(wallet)

        val first = async { client.swap(wallet) }
        client.state.first { it is JupiterSwapState.AwaitingWalletSignature }
        assertEquals(JupiterSwapOutcome.AlreadyInProgress, client.swap(wallet))

        assertTrue(first.await() is JupiterSwapOutcome.Submitted)
        assertNull(chain.confirm(wallet.sent.single()))
        assertTrue(chain.lamports(wallet.address) > FUNDS - 2 * swapLamports)
        report("double tap: second call AlreadyInProgress, money swapped once")
    }

    @Test
    fun `a swap that fails on-chain is never reported as a success`() = runBlocking {
        // Enough for the network fee, not for the swap.
        val wallet = LocalWallet(chain).funded(lamports = 8_000_000)

        val outcome = client(wallet).swap(wallet)

        assertTrue(outcome is JupiterSwapOutcome.Submitted, "$outcome")
        val error = chain.confirm(wallet.sent.single())
        assertNotNull(error)
        assertEquals(0, chain.tokenBalance(wallet.address, JupiterConstants.USDC_MINT))
        report("failed on-chain: Submitted only, and the chain reports $error")
    }

    @Test
    fun `no network means Failure and nothing spent`() = runBlocking {
        val wallet = LocalWallet(chain).funded()
        val offline = JupiterAndroidClient(JupiterClient(baseUrl = "http://127.0.0.1:9"), wallet)

        val outcome = offline.swap(wallet)

        assertTrue(outcome is JupiterSwapOutcome.Failure, "$outcome")
        assertNothingSpent(wallet)
        report("no network: Failure, nothing spent")
    }

    private fun client(wallet: LocalWallet) = JupiterAndroidClient(JupiterClient.keyless(), wallet)

    private suspend fun JupiterAndroidClient.swap(
        wallet: LocalWallet,
        timeoutMs: Long = 60_000,
        review: suspend (SwapReviewContext) -> Boolean = { true }
    ) = swapViaMwaSendInternal(null, request, wallet.address, onReviewTransaction = review, timeoutMs = timeoutMs)

    private fun assertNothingSpent(wallet: LocalWallet) {
        assertTrue(wallet.sent.isEmpty())
        assertEquals(FUNDS, chain.lamports(wallet.address))
    }

    private fun report(line: String) {
        File("build/fork-swaps.txt").apply { parentFile.mkdirs() }.appendText("- $line\n")
    }

    private companion object {
        const val FUNDS = 1_000_000_000L
    }

    /** Throwaway wallet that signs with a new key and broadcasts to the local chain only. */
    private class LocalWallet(
        private val chain: LocalChain,
        private val onSend: suspend (LocalWallet, ByteArray) -> MwaSendResult = { self, tx ->
            MwaSendResult.Sent(self.signAndBroadcast(tx))
        }
    ) : MwaSwapGateway {
        private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        private val publicKey = keys.public.encoded.takeLast(32).toByteArray()
        val address: String = JupiterValidation.encodeBase58(publicKey)
        val sent = mutableListOf<String>()

        fun funded(lamports: Long = FUNDS) = apply { chain.setLamports(address, lamports) }

        fun signAndBroadcast(unsigned: ByteArray): String {
            check(unsigned[0].toInt() == 1) { "Expected a single signer" }
            val message = unsigned.copyOfRange(65, unsigned.size)
            val signature = Signature.getInstance("Ed25519").run {
                initSign(keys.private)
                update(message)
                sign()
            }
            val signed = unsigned.copyOf().also { signature.copyInto(it, 1) }
            return chain.send(signed).also { sent += it }
        }

        override suspend fun signTransaction(sender: ActivityResultSender?, unsignedTxBytes: ByteArray) =
            throw UnsupportedOperationException("Ultra lands transactions on mainnet, not on a local copy")

        override suspend fun signAndSendTransaction(sender: ActivityResultSender?, unsignedTxBytes: ByteArray) =
            onSend(this, unsignedTxBytes)
    }

    /** Minimal JSON-RPC client. Refuses any host other than this machine. */
    private class LocalChain(url: String) {
        private val uri = URI(url).also { require(it.host == "127.0.0.1" || it.host == "localhost") { "Local RPC only" } }

        fun setLamports(address: String, lamports: Long) {
            call("surfnet_setAccount", buildJsonArray {
                add(address)
                add(buildJsonObject { put("lamports", lamports) })
            })
            assertEquals(lamports, lamports(address))
        }

        fun lamports(address: String): Long =
            call("getBalance", buildJsonArray { add(address) }).jsonObject.getValue("value").jsonPrimitive.long

        fun tokenBalance(owner: String, mint: String): Long =
            call("getTokenAccountsByOwner", buildJsonArray {
                add(owner)
                add(buildJsonObject { put("mint", mint) })
                add(buildJsonObject { put("encoding", "jsonParsed") })
            }).jsonObject.getValue("value").jsonArray.sumOf { account ->
                listOf("account", "data", "parsed", "info", "tokenAmount", "amount")
                    .fold(account) { node, key -> node.jsonObject.getValue(key) }.jsonPrimitive.content.toLong()
            }

        fun send(transaction: ByteArray): String =
            call("sendTransaction", buildJsonArray {
                add(Base64.getEncoder().encodeToString(transaction))
                add(buildJsonObject { put("encoding", "base64"); put("skipPreflight", true) })
            }).jsonPrimitive.content

        /** Waits for [signature] and returns its on-chain error, or null when it succeeded. */
        fun confirm(signature: String): String? {
            repeat(60) {
                val status = call("getSignatureStatuses", buildJsonArray { add(buildJsonArray { add(signature) }) })
                    .jsonObject.getValue("value").jsonArray.first()
                if (status is JsonObject) return status["err"]?.takeIf { it !is JsonNull }?.toString()
                Thread.sleep(500)
            }
            throw AssertionError("$signature was not confirmed")
        }

        private fun call(method: String, params: JsonArray): JsonElement {
            val body = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", method)
                put("params", params)
            }
            val connection = uri.toURL().openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            val answer = Json.parseToJsonElement(connection.inputStream.bufferedReader().readText()).jsonObject
            answer["error"]?.let { throw IllegalStateException("$method: $it") }
            return answer.getValue("result")
        }
    }
}
