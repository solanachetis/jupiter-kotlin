package io.github.solanachetis.jupiter

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import java.io.Closeable

/**
 * Raw HTTP response returned by [JupiterHttpTransport].
 */
data class HttpResult(
    val statusCode: Int,
    val body: String
) {
    val isSuccess: Boolean get() = statusCode in 200..299
}

/**
 * Pluggable HTTP transport for [JupiterClient].
 *
 * Implement this interface to plug OkHttp, Retrofit, or any existing HTTP client into
 * `jupiter-core` without using Ktor CIO.
 *
 * On a network failure, throw [JupiterApiException] or [java.io.IOException]. Give `postJson` a long
 * timeout (about 60 s): Jupiter answers `/execute` only once it knows what happened to the swap.
 */
interface JupiterHttpTransport {
    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): HttpResult
    suspend fun postJson(url: String, body: String, headers: Map<String, String> = emptyMap()): HttpResult
}

/**
 * Exception thrown on HTTP errors, network failures, malformed JSON, or Jupiter API errors.
 * Never includes secret API key headers in messages.
 */
class JupiterApiException(
    message: String,
    val httpStatus: Int? = null,
    /** The `code` or `errorCode` of Jupiter's answer, if any. */
    val errorCode: Int? = null,
    cause: Throwable? = null,
    /** Transaction signature sent along with the error, if any: use it to check what happened. */
    val signature: String? = null
) : RuntimeException(message, cause)

/**
 * Default [JupiterHttpTransport] backed by Ktor [HttpClient].
 */
class KtorJupiterHttpTransport(
    private val httpClient: HttpClient = defaultHttpClient(),
    private val ownsClient: Boolean = true
) : JupiterHttpTransport, Closeable {

    override suspend fun get(url: String, headers: Map<String, String>): HttpResult {
        return try {
            val response = httpClient.get(url) {
                headers.forEach { (k, v) -> header(k, v) }
            }
            HttpResult(statusCode = response.status.value, body = response.bodyAsText())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw JupiterApiException("Network error on GET $url: ${e.message}", cause = e)
        }
    }

    override suspend fun postJson(url: String, body: String, headers: Map<String, String>): HttpResult {
        return try {
            val response = httpClient.post(url) {
                contentType(ContentType.Application.Json)
                headers.forEach { (k, v) -> header(k, v) }
                setBody(body)
                // Only when the plugin is there: some engines refuse this setting otherwise.
                if (url.endsWith("/execute") && httpClient.pluginOrNull(HttpTimeout) != null) {
                    timeout {
                        requestTimeoutMillis = EXECUTE_TIMEOUT_MS
                        socketTimeoutMillis = EXECUTE_TIMEOUT_MS
                    }
                }
            }
            HttpResult(statusCode = response.status.value, body = response.bodyAsText())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw JupiterApiException("Network error on POST $url: ${e.message}", cause = e)
        }
    }

    override fun close() {
        if (ownsClient) {
            httpClient.close()
        }
    }

    private companion object {
        const val REQUEST_TIMEOUT_MS = 15_000L

        /** A swap can take tens of seconds to be settled. Giving up early only hides its result. */
        const val EXECUTE_TIMEOUT_MS = 60_000L

        fun defaultHttpClient() = HttpClient(CIO) {
            install(HttpTimeout) { requestTimeoutMillis = REQUEST_TIMEOUT_MS }
        }
    }
}
