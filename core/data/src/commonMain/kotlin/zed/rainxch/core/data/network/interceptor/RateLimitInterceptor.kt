package zed.rainxch.core.data.network.interceptor

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpClientPlugin
import io.ktor.client.statement.HttpReceivePipeline
import io.ktor.client.statement.request
import io.ktor.http.Headers
import io.ktor.util.AttributeKey
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.repository.RateLimitRepository

// Marks a request the user did not ask for, so an exhausted limit does not open the rate limit dialog.
val QUIET_RATE_LIMIT: AttributeKey<Boolean> = AttributeKey("QuietRateLimit")

class RateLimitInterceptor(
    private val rateLimitRepository: RateLimitRepository,
) {
    class Config {
        var rateLimitRepository: RateLimitRepository? = null
    }

    companion object Plugin : HttpClientPlugin<Config, RateLimitInterceptor> {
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

                parseRateLimitFromHeaders(response.headers)?.let { rateLimitInfo ->
                    val isErrorResponse = response.status.value == 403 || response.status.value == 429
                    val isQuiet = response.request.attributes.contains(QUIET_RATE_LIMIT)
                    plugin.rateLimitRepository.updateRateLimit(
                        rateLimitInfo = rateLimitInfo,
                        notifyExhausted = isErrorResponse && rateLimitInfo.isExhausted && !isQuiet,
                    )

                    if (isErrorResponse && rateLimitInfo.isExhausted) {
                        throw RateLimitException(rateLimitInfo)
                    }
                }

                proceedWith(subject)
            }
        }

        private fun parseRateLimitFromHeaders(headers: Headers): RateLimitInfo? {
            return try {
                val limitHeader =
                    headers["X-RateLimit-Limit"]
                        ?: return null.also { Logger.w { "Missing X-RateLimit-Limit" } }
                val limit =
                    limitHeader.toIntOrNull()
                        ?: return null.also { Logger.w { "Malformed X-RateLimit-Limit: $limitHeader" } }
                val remainingHeader =
                    headers["X-RateLimit-Remaining"]
                        ?: return null.also { Logger.w { "Missing X-RateLimit-Remaining" } }
                val remaining =
                    remainingHeader.toIntOrNull()
                        ?: return null.also { Logger.w { "Malformed X-RateLimit-Remaining: $remainingHeader" } }
                val resetHeader =
                    headers["X-RateLimit-Reset"]
                        ?: return null.also { Logger.w { "Missing X-RateLimit-Reset" } }
                val reset =
                    resetHeader.toLongOrNull()
                        ?: return null.also { Logger.w { "Malformed X-RateLimit-Reset: $resetHeader" } }
                val resource = headers["X-RateLimit-Resource"] ?: "core"

                RateLimitInfo(limit, remaining, reset, resource)
            } catch (e: Exception) {
                Logger.e(e) { "Failed to parse rate limit headers" }
                null
            }
        }
    }
}
