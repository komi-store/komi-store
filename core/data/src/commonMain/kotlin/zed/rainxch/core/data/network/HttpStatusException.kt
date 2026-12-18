package zed.rainxch.core.data.network

import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders

// Neutral HTTP status failure for direct Ktor calls. Kept separate from BackendException so a
// third-party/GitHub status code is never confused with the Komi backend's own error contract.
class HttpStatusException(
    val statusCode: Int,
    description: String = "",
    val retryAfterHeader: String? = null,
    val retryAfterSeconds: Long? = null,
    val resetEpochSeconds: Long? = null,
    val httpDateHeader: String? = null,
    val limit: Int? = null,
    val remaining: Int? = null,
) : Exception("HTTP $statusCode: $description") {
    val isRateLimitedResponse: Boolean
        get() =
            statusCode == HTTP_TOO_MANY_REQUESTS ||
                (statusCode == HTTP_FORBIDDEN && (remaining == 0 || retryAfterHeader != null))

    companion object {
        fun fromResponse(response: HttpResponse): HttpStatusException {
            val retryAfterHeader = response.headers[HttpHeaders.RetryAfter]
            return HttpStatusException(
                statusCode = response.status.value,
                description = response.status.description,
                retryAfterHeader = retryAfterHeader,
                retryAfterSeconds = retryAfterHeader?.trim()?.toLongOrNull(),
                resetEpochSeconds = response.headers["X-RateLimit-Reset"]?.toLongOrNull(),
                httpDateHeader = response.headers[HttpHeaders.Date],
                limit = response.headers["X-RateLimit-Limit"]?.toIntOrNull(),
                remaining = response.headers["X-RateLimit-Remaining"]?.toIntOrNull(),
            )
        }

        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_TOO_MANY_REQUESTS = 429
    }
}
