package zed.rainxch.core.data.network

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.coroutines.cancellation.CancellationException

// Shared 429 parser for every backend caller. Retry-After (numeric or HTTP-date) and the JSON
// body's retry_after are both preserved even when Content-Length is absent (chunked/HTTP2).
internal suspend fun HttpResponse.toRateLimitedException(): RateLimitedException {
    val retryAfterHeader = headers[HttpHeaders.RetryAfter]
    val headerRetryAfter = retryAfterHeader?.trim()?.toLongOrNull()
    val resetEpoch = headers["X-RateLimit-Reset"]?.toLongOrNull()
    val limit = headers["X-RateLimit-Limit"]?.toIntOrNull()
    val httpDate = headers[HttpHeaders.Date]
    val bodyRetryAfter = parseRateLimitBodySeconds(this)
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

private suspend fun parseRateLimitBodySeconds(response: HttpResponse): Long? =
    try {
        val text = response.bodyAsText()
        if (text.isBlank()) {
            null
        } else {
            val obj = Json.parseToJsonElement(text) as? JsonObject
            (obj?.get("retry_after") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
