package zed.rainxch.core.data.network.interceptor

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpClientPlugin
import io.ktor.client.statement.HttpReceivePipeline
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.util.AttributeKey
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.repository.RateLimitRepository

class RateLimitInterceptor(
    private val rateLimitRepository: RateLimitRepository,
) {
    class Config {
        var rateLimitRepository: RateLimitRepository? = null
    }

    companion object Plugin : HttpClientPlugin<Config, RateLimitInterceptor> {
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_TOO_MANY_REQUESTS = 429

        override val key: AttributeKey<RateLimitInterceptor> =
            AttributeKey("RateLimitInterceptor")

        override fun prepare(block: Config.() -> Unit): RateLimitInterceptor {
            val config = Config().apply(block)
            return RateLimitInterceptor(
                rateLimitRepository =
                    requireNotNull(config.rateLimitRepository) {
                        "RateLimitRepository must be provided"
                    },
            )
        }

        override fun install(
            plugin: RateLimitInterceptor,
            scope: HttpClient,
        ) {
            scope.receivePipeline.intercept(HttpReceivePipeline.State) {
                val response = subject
                val statusCode = response.status.value
                val isErrorResponse = statusCode == HTTP_FORBIDDEN || statusCode == HTTP_TOO_MANY_REQUESTS

                parseRateLimitFromHeaders(response.headers, statusCode)?.let { rateLimitInfo ->
                    plugin.rateLimitRepository.updateRateLimit(
                        rateLimitInfo = rateLimitInfo,
                        notifyExhausted = isErrorResponse && rateLimitInfo.isExhausted,
                    )

                    val rateLimitedError =
                        statusCode == HTTP_TOO_MANY_REQUESTS ||
                            rateLimitInfo.isExhausted ||
                            rateLimitInfo.retryAfterHeader != null
                    if (isErrorResponse && rateLimitedError) {
                        throw RateLimitException(rateLimitInfo)
                    }
                }

                proceedWith(subject)
            }
        }

        @Suppress("ReturnCount", "TooGenericExceptionCaught")
        internal fun parseRateLimitFromHeaders(
            headers: Headers,
            statusCode: Int = 200,
        ): RateLimitInfo? {
            return try {
                val retryAfterHeader = headers[HttpHeaders.RetryAfter]?.trim()?.takeIf { it.isNotEmpty() }
                val retryAfterSeconds = retryAfterHeader?.toLongOrNull()
                val serverDateHeader = headers[HttpHeaders.Date]?.trim()?.takeIf { it.isNotEmpty() }
                val resource = headers["X-RateLimit-Resource"] ?: "core"
                val limit = headers["X-RateLimit-Limit"]?.toIntOrNull()
                val remaining = headers["X-RateLimit-Remaining"]?.toIntOrNull()
                val reset = headers["X-RateLimit-Reset"]?.toLongOrNull()

                if (limit != null && remaining != null && reset != null) {
                    return RateLimitInfo(
                        limit = limit,
                        remaining = remaining,
                        resetTimestamp = reset,
                        resource = resource,
                        retryAfterSeconds = retryAfterSeconds,
                        serverDateHeader = serverDateHeader,
                        retryAfterHeader = retryAfterHeader,
                    )
                }

                val rateLimitedError =
                    statusCode == HTTP_TOO_MANY_REQUESTS ||
                        (
                            statusCode == HTTP_FORBIDDEN &&
                                (remaining == 0 || retryAfterHeader != null)
                        )
                if (rateLimitedError) {
                    return RateLimitInfo(
                        limit = limit ?: 0,
                        remaining = remaining ?: 0,
                        resetTimestamp = reset ?: 0L,
                        resource = resource,
                        retryAfterSeconds = retryAfterSeconds,
                        serverDateHeader = serverDateHeader,
                        retryAfterHeader = retryAfterHeader,
                    )
                }

                null
            } catch (e: Exception) {
                Logger.e(e) { "Failed to parse rate limit headers" }
                null
            }
        }
    }
}
