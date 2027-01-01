@file:Suppress("MatchingDeclarationName")

package zed.rainxch.core.data.network.interceptor

import co.touchlab.kermit.Logger
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.currentCoroutineContext
import zed.rainxch.core.data.network.isBackgroundRequestActive
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.repository.RateLimitRepository

private const val HTTP_FORBIDDEN = 403
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val GITHUB_API_HOST = "api.github.com"

class RateLimitInterceptorConfig {
    var rateLimitRepository: RateLimitRepository? = null
}

val RateLimitInterceptor =
    createClientPlugin("RateLimitInterceptor", ::RateLimitInterceptorConfig) {
        val rateLimitRepository =
            requireNotNull(pluginConfig.rateLimitRepository) {
                "RateLimitRepository must be provided"
            }
        onResponse { response ->
            val requestHost = response.call.request.url.host
            if (!requestHost.equals(GITHUB_API_HOST, ignoreCase = true)) return@onResponse
            val statusCode = response.status.value
            val isErrorResponse = statusCode == HTTP_FORBIDDEN || statusCode == HTTP_TOO_MANY_REQUESTS
            parseRateLimitFromHeaders(response.headers, statusCode)?.let { rateLimitInfo ->
                val isBackground = currentCoroutineContext().isBackgroundRequestActive()
                val rateLimitedError =
                    statusCode == HTTP_TOO_MANY_REQUESTS ||
                        rateLimitInfo.isExhausted ||
                        rateLimitInfo.retryAfterHeader != null
                rateLimitRepository.updateRateLimit(
                    rateLimitInfo = rateLimitInfo,
                    notifyExhausted = isErrorResponse && rateLimitedError && !isBackground,
                )
                if (isErrorResponse && rateLimitedError) {
                    throw RateLimitException(rateLimitInfo)
                }
            }
        }
    }

@Suppress("ReturnCount", "TooGenericExceptionCaught")
internal fun parseRateLimitFromHeaders(
    headers: Headers,
    statusCode: Int = 200,
): RateLimitInfo? =
    try {
        val retryAfterHeader = headers[HttpHeaders.RetryAfter]?.trim()?.takeIf { it.isNotEmpty() }
        val retryAfterSeconds = retryAfterHeader?.toLongOrNull()
        val serverDateHeader = headers[HttpHeaders.Date]?.trim()?.takeIf { it.isNotEmpty() }
        val resource = headers["X-RateLimit-Resource"] ?: "core"
        val limit = headers["X-RateLimit-Limit"]?.toIntOrNull()
        val remaining = headers["X-RateLimit-Remaining"]?.toIntOrNull()
        val reset = headers["X-RateLimit-Reset"]?.toLongOrNull()

        val hasStandardQuota = limit != null && remaining != null && reset != null
        val isRateLimitedError =
            statusCode == HTTP_TOO_MANY_REQUESTS ||
                (statusCode == HTTP_FORBIDDEN && (remaining == 0 || retryAfterHeader != null))

        if (hasStandardQuota || isRateLimitedError) {
            RateLimitInfo(
                limit = limit ?: 0,
                remaining = remaining ?: 0,
                resetTimestamp = reset ?: 0L,
                resource = resource,
                retryAfterSeconds = retryAfterSeconds,
                serverDateHeader = serverDateHeader,
                retryAfterHeader = retryAfterHeader,
            )
        } else {
            null
        }
    } catch (e: Exception) {
        Logger.e(e) { "Failed to parse rate limit headers" }
        null
    }
