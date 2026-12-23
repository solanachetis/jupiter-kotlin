package io.github.solanachetis.jupiter

import io.ktor.client.*
import io.ktor.client.engine.cio.*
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
    val errorCode: Int? = null,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/**
 * Default [JupiterHttpTransport] backed by Ktor [HttpClient].
 */
class KtorJupiterHttpTransport(
    private val httpClient: HttpClient = HttpClient(CIO),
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
}
