@file:Suppress("MatchingDeclarationName")

package zed.rainxch.core.data.network

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.coroutines.cancellation.CancellationException

@Serializable
internal data class BackendErrorPayload(
    val error: String? = null,
    @SerialName("retry_after")
    val retryAfter: Long? = null,
)

private val BACKEND_ERROR_JSON =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

internal suspend fun HttpResponse.parseBackendErrorPayload(): BackendErrorPayload? =
    try {
        val text = bodyAsText()
        if (text.isBlank()) {
            null
        } else {
            BACKEND_ERROR_JSON.decodeFromString(BackendErrorPayload.serializer(), text)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

// Shared 429 parser for every backend caller. Retry-After (numeric or HTTP-date) and the JSON
// body's retry_after are both preserved even when Content-Length is absent (chunked/HTTP2).
internal suspend fun HttpResponse.toRateLimitedException(): RateLimitedException {
    val retryAfterHeader = headers[HttpHeaders.RetryAfter]
    val headerRetryAfter = retryAfterHeader?.trim()?.toLongOrNull()
    val resetEpoch = headers["X-RateLimit-Reset"]?.toLongOrNull()
    val limit = headers["X-RateLimit-Limit"]?.toIntOrNull()
    val httpDate = headers[HttpHeaders.Date]
    val bodyRetryAfter = parseBackendErrorPayload()?.retryAfter
    val effectiveRetryAfter = bodyRetryAfter ?: headerRetryAfter
    BackendRateLimitTracker.record(this, bodyRetryAfterSeconds = effectiveRetryAfter)
    return RateLimitedException(
        retryAfterSeconds = effectiveRetryAfter,
        resetEpochSeconds = resetEpoch,
        limit = limit,
        httpDateHeader = httpDate,
        retryAfterHeader = retryAfterHeader,
    )
}
