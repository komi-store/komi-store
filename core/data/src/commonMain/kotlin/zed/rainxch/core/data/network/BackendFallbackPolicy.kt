package zed.rainxch.core.data.network

import zed.rainxch.core.data.scheduling.RateLimitDurationResolver
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

@Deprecated(
    message = "Use the two-argument policy with the real signed-in/canFallbackToNextHop state; this overload ignores authentication.",
    replaceWith = ReplaceWith("shouldFallbackToGithubOrRethrow(cause, isSignedIn)"),
)
fun shouldFallbackToGithubOrRethrow(cause: Throwable): Boolean =
    when (cause) {
        is CancellationException -> throw cause
        is GatewayAccessDeniedException -> throw cause
        is GatewaySwitchHopException -> true
        is RateLimitedException -> throw cause.toDomainRateLimitException()
        is BackendException -> cause.statusCode in 500..599
        else -> true
    }

fun shouldFallbackToGithubOrRethrow(
    cause: Throwable,
    isSignedIn: Boolean,
): Boolean =
    when (cause) {
        is CancellationException -> {
            throw cause
        }

        is GatewayAccessDeniedException -> {
            throw cause
        }

        is GatewaySwitchHopException -> {
            isSignedIn
        }

        is RateLimitedException -> {
            throw cause.toDomainRateLimitException()
        }

        is BackendException -> {
            cause.statusCode in 500..599 ||
                (isSignedIn && cause.statusCode in setOf(401, 403, 404))
        }

        else -> {
            true
        }
    }

private fun RateLimitedException.toDomainRateLimitException(): RateLimitException {
    val nowMs = Clock.System.now().toEpochMilliseconds()
    val resolved =
        RateLimitDurationResolver.resolve(
            retryAfterHeader = retryAfterHeader,
            retryAfterSeconds = retryAfterSeconds,
            resetEpochSeconds = resetEpochSeconds,
            httpDateHeader = httpDateHeader,
            localWallNowMs = nowMs,
            maxCooldownMs = RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS,
        )
    val reset = resetEpochSeconds?.takeIf { it > 0L } ?: ((nowMs + resolved.durationMs) / MILLIS_PER_SECOND)
    return RateLimitException(
        rateLimitInfo =
            RateLimitInfo(
                limit = limit ?: 0,
                remaining = 0,
                resetTimestamp = reset,
                resource = "backend",
                retryAfterSeconds = retryAfterSeconds,
                serverDateHeader = httpDateHeader,
                retryAfterHeader = retryAfterHeader,
            ),
    )
}

private const val MILLIS_PER_SECOND = 1_000L
