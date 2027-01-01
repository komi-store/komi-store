package zed.rainxch.core.data.scheduling

import io.ktor.http.fromHttpToGmtDate

// Resolves upstream rate-limit cooldowns using strict priority:
// relative Retry-After seconds (+1s padding; 0 -> 1s) > HTTP-date Retry-After (+1s) >
// X-RateLimit-Reset (only when x-ratelimit-remaining == 0, +1s) > headerless fallback
// (15s for own backend/mirrors; GitHub starts at 60s and doubles, stopping auto-retry after cap).
internal object RateLimitDurationResolver {
    const val MIN_COOLDOWN_MS = 1_000L
    const val SAFETY_PADDING_MS = 1_000L
    const val MISSING_HEADERS_OTHER_FALLBACK_MS = 15_000L
    const val MISSING_HEADERS_GITHUB_BASE_MS = 60_000L
    const val MAX_GITHUB_HEADERLESS_AUTO_ATTEMPTS = 4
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
        val stopAutoRetry: Boolean = false,
    )

    @Suppress("ReturnCount", "LongParameterList")
    fun resolve(
        retryAfterHeader: String? = null,
        retryAfterSeconds: Long? = null,
        resetEpochSeconds: Long? = null,
        httpDateHeader: String? = null,
        localWallNowMs: Long,
        maxCooldownMs: Long,
        remaining: Int? = null,
        isGithub: Boolean = maxCooldownMs >= GITHUB_MAX_COOLDOWN_MS,
        consecutiveHeaderlessAttempts: Int = 1,
    ): ResolvedCooldown {
        val parsedServerDateMs = httpDateHeader?.let(::parseHttpDateEpochMs)
        val trimmedRetryAfter = retryAfterHeader?.trim()?.takeIf { it.isNotEmpty() }
        val numericRetryAfter = retryAfterSeconds ?: trimmedRetryAfter?.toLongOrNull()

        if (numericRetryAfter != null) {
            val paddedMs = numericRetryAfter.coerceAtLeast(0L) * MILLIS_PER_SECOND + SAFETY_PADDING_MS
            return clamp(
                rawDurationMs = paddedMs,
                source = Source.RetryAfterSeconds,
                maxCooldownMs = maxCooldownMs,
            )
        }

        if (trimmedRetryAfter != null) {
            val retryAfterDateMs = parseHttpDateEpochMs(trimmedRetryAfter)
            if (retryAfterDateMs != null) {
                val baseMs = parsedServerDateMs ?: localWallNowMs
                return clamp(
                    rawDurationMs = (retryAfterDateMs - baseMs).coerceAtLeast(0L) + SAFETY_PADDING_MS,
                    source = Source.RetryAfterHttpDate,
                    maxCooldownMs = maxCooldownMs,
                )
            }
        }

        // Only consult X-RateLimit-Reset when the primary quota is actually exhausted (remaining == 0).
        val quotaExhausted = remaining == null || remaining == 0
        if (quotaExhausted && resetEpochSeconds != null && resetEpochSeconds > 0L) {
            val resetMs = resetEpochSeconds * MILLIS_PER_SECOND
            return if (parsedServerDateMs != null) {
                clamp(
                    rawDurationMs = (resetMs - parsedServerDateMs).coerceAtLeast(0L) + SAFETY_PADDING_MS,
                    source = Source.ResetMinusServerDate,
                    maxCooldownMs = maxCooldownMs,
                )
            } else {
                clamp(
                    rawDurationMs = (resetMs - localWallNowMs).coerceAtLeast(0L) + SAFETY_PADDING_MS,
                    source = Source.ResetMinusLocalClock,
                    maxCooldownMs = maxCooldownMs,
                )
            }
        }

        return resolveHeaderlessFallback(
            isGithub = isGithub,
            consecutiveAttempts = consecutiveHeaderlessAttempts,
            maxCooldownMs = maxCooldownMs,
        )
    }

    private fun resolveHeaderlessFallback(
        isGithub: Boolean,
        consecutiveAttempts: Int,
        maxCooldownMs: Long,
    ): ResolvedCooldown {
        if (!isGithub) {
            return ResolvedCooldown(
                durationMs = MISSING_HEADERS_OTHER_FALLBACK_MS.coerceAtMost(maxCooldownMs),
                rawDurationMs = null,
                source = Source.MissingHeadersFallback,
                wasClamped = true,
                clampReason = "missingHeaders",
                stopAutoRetry = false,
            )
        }
        val attempt = consecutiveAttempts.coerceAtLeast(1)
        val shift = (attempt - 1).coerceAtMost(MAX_GITHUB_HEADERLESS_AUTO_ATTEMPTS)
        val backedOffMs = (MISSING_HEADERS_GITHUB_BASE_MS shl shift).coerceAtMost(maxCooldownMs)
        return ResolvedCooldown(
            durationMs = backedOffMs,
            rawDurationMs = null,
            source = Source.MissingHeadersFallback,
            wasClamped = true,
            clampReason = "missingHeaders",
            stopAutoRetry = attempt >= MAX_GITHUB_HEADERLESS_AUTO_ATTEMPTS,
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
