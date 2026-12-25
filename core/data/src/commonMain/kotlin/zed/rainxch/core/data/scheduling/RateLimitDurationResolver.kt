package zed.rainxch.core.data.scheduling

import io.ktor.http.fromHttpToGmtDate

// Resolves upstream rate-limit cooldowns using strict priority:
// relative Retry-After seconds > X-RateLimit-Reset minus HTTP Date > local wall clock,
// and always clamps into [60s, maxCap] so skewed clocks or missing headers stay bounded.
internal object RateLimitDurationResolver {
    const val MIN_COOLDOWN_MS = 60_000L
    const val GITHUB_MAX_COOLDOWN_MS = 65 * 60_000L
    const val OTHER_MAX_COOLDOWN_MS = 15 * 60_000L

    private const val MILLIS_PER_SECOND = 1_000L

    enum class Source {
        RetryAfterSeconds,
        RetryAfterHttpDate,
        ResetMinusServerDate,
        ResetMinusLocalClock,
        MissingHeadersFallback,
    }

    data class ResolvedCooldown(
        val durationMs: Long,
        val rawDurationMs: Long?,
        val source: Source,
        val wasClamped: Boolean,
        val clampReason: String?,
    )

    @Suppress("ReturnCount")
    fun resolve(
        retryAfterHeader: String? = null,
        retryAfterSeconds: Long? = null,
        resetEpochSeconds: Long? = null,
        httpDateHeader: String? = null,
        localWallNowMs: Long,
        maxCooldownMs: Long,
    ): ResolvedCooldown {
        val parsedServerDateMs = httpDateHeader?.let(::parseHttpDateEpochMs)
        val trimmedRetryAfter = retryAfterHeader?.trim()?.takeIf { it.isNotEmpty() }
        val numericRetryAfter = retryAfterSeconds ?: trimmedRetryAfter?.toLongOrNull()

        if (numericRetryAfter != null) {
            return clamp(
                rawDurationMs = numericRetryAfter * MILLIS_PER_SECOND,
                source = Source.RetryAfterSeconds,
                maxCooldownMs = maxCooldownMs,
            )
        }

        if (trimmedRetryAfter != null) {
            val retryAfterDateMs = parseHttpDateEpochMs(trimmedRetryAfter)
            if (retryAfterDateMs != null) {
                val baseMs = parsedServerDateMs ?: localWallNowMs
                return clamp(
                    rawDurationMs = retryAfterDateMs - baseMs,
                    source = Source.RetryAfterHttpDate,
                    maxCooldownMs = maxCooldownMs,
                )
            }
        }

        if (resetEpochSeconds != null && resetEpochSeconds > 0L) {
            val resetMs = resetEpochSeconds * MILLIS_PER_SECOND
            return if (parsedServerDateMs != null) {
                clamp(
                    rawDurationMs = resetMs - parsedServerDateMs,
                    source = Source.ResetMinusServerDate,
                    maxCooldownMs = maxCooldownMs,
                )
            } else {
                clamp(
                    rawDurationMs = resetMs - localWallNowMs,
                    source = Source.ResetMinusLocalClock,
                    maxCooldownMs = maxCooldownMs,
                )
            }
        }

        return ResolvedCooldown(
            durationMs = MIN_COOLDOWN_MS,
            rawDurationMs = null,
            source = Source.MissingHeadersFallback,
            wasClamped = true,
            clampReason = "missingHeaders",
        )
    }

    fun parseHttpDateEpochMs(header: String): Long? =
        header
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.let { trimmed ->
                // Reject rolled-over calendar dates such as "31 Feb" where GMTDate wraps into the next month.
                runCatching { trimmed.fromHttpToGmtDate() }
                    .getOrNull()
                    ?.takeIf { gmt -> trimmed.contains(gmt.month.value, ignoreCase = true) }
                    ?.timestamp
            }

    private fun clamp(
        rawDurationMs: Long,
        source: Source,
        maxCooldownMs: Long,
    ): ResolvedCooldown =
        when {
            rawDurationMs < MIN_COOLDOWN_MS -> {
                ResolvedCooldown(
                    durationMs = MIN_COOLDOWN_MS,
                    rawDurationMs = rawDurationMs,
                    source = source,
                    wasClamped = true,
                    clampReason = "belowMinFloor",
                )
            }

            rawDurationMs > maxCooldownMs -> {
                ResolvedCooldown(
                    durationMs = maxCooldownMs,
                    rawDurationMs = rawDurationMs,
                    source = source,
                    wasClamped = true,
                    clampReason = "aboveMaxCap",
                )
            }

            else -> {
                ResolvedCooldown(
                    durationMs = rawDurationMs,
                    rawDurationMs = rawDurationMs,
                    source = source,
                    wasClamped = false,
                    clampReason = null,
                )
            }
        }
}
