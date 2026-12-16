package zed.rainxch.core.data.scheduling

// Resolves upstream rate-limit cooldowns using strict priority:
// relative Retry-After seconds > X-RateLimit-Reset minus HTTP Date > local wall clock,
// and always clamps into [60s, maxCap] so skewed clocks or missing headers stay bounded.
internal object RateLimitDurationResolver {
    const val MIN_COOLDOWN_MS = 60_000L
    const val GITHUB_MAX_COOLDOWN_MS = 65 * 60_000L
    const val OTHER_MAX_COOLDOWN_MS = 15 * 60_000L

    private const val MILLIS_PER_SECOND = 1_000L
    private const val SECONDS_PER_MINUTE = 60L
    private const val SECONDS_PER_HOUR = 3_600L
    private const val SECONDS_PER_DAY = 86_400L
    private const val FEBRUARY = 2
    private const val YEARS_PER_ERA = 400
    private const val DAYS_PER_ERA = 146_097L
    private const val DAYS_PER_YEAR = 365
    private const val EPOCH_DAY_OFFSET = 719_468L
    private const val DAYS_COEFF = 153
    private const val DAYS_OFFSET = 2
    private const val DAYS_DIVISOR = 5
    private const val MONTH_SHIFT_AFTER_FEB = 3
    private const val MONTH_SHIFT_BEFORE_MAR = 9
    private const val MIN_YEAR = 1970
    private const val MAX_YEAR = 9999
    private const val MAX_HOUR = 23
    private const val MAX_MINUTE_OR_SECOND = 59
    private const val IMF_TOKEN_COUNT = 6
    private const val YEAR_TOKEN_INDEX = 3
    private const val TIME_PART_COUNT = 3
    private const val CENTURY_DIVISOR = 100
    private const val LEAP_YEAR_DIVISOR = 4
    private const val DAYS_28 = 28
    private const val DAYS_29 = 29
    private const val DAYS_30 = 30
    private const val DAYS_31 = 31

    private val THIRTY_ONE_DAY_MONTHS = setOf(1, 3, 5, 7, 8, 10, 12)
    private val THIRTY_DAY_MONTHS = setOf(4, 6, 9, 11)

    private val VALID_WEEKDAYS = setOf("mon,", "tue,", "wed,", "thu,", "fri,", "sat,", "sun,")
    private val MONTHS =
        mapOf(
            "jan" to 1,
            "feb" to 2,
            "mar" to 3,
            "apr" to 4,
            "may" to 5,
            "jun" to 6,
            "jul" to 7,
            "aug" to 8,
            "sep" to 9,
            "oct" to 10,
            "nov" to 11,
            "dec" to 12,
        )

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

    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    fun parseHttpDateEpochMs(header: String): Long? {
        val tokens = header.trim().split(Regex("\\s+"))
        if (tokens.size != IMF_TOKEN_COUNT) return null
        if (tokens[0].lowercase() !in VALID_WEEKDAYS) return null

        val day = tokens[1].toIntOrNull() ?: return null
        val month = MONTHS[tokens[2].lowercase()] ?: return null
        val year = tokens[YEAR_TOKEN_INDEX].toIntOrNull() ?: return null
        if (year !in MIN_YEAR..MAX_YEAR) return null

        val maxDay = daysInMonth(year, month)
        if (day !in 1..maxDay) return null

        val tz = tokens[IMF_TOKEN_COUNT - 1].uppercase()
        if (tz != "GMT" && tz != "UTC") return null

        val timeParts = tokens[IMF_TOKEN_COUNT - 2].split(':')
        if (timeParts.size != TIME_PART_COUNT) return null
        val hour = timeParts[0].toIntOrNull() ?: return null
        val minute = timeParts[1].toIntOrNull() ?: return null
        val second = timeParts[2].toIntOrNull() ?: return null
        if (hour !in 0..MAX_HOUR || minute !in 0..MAX_MINUTE_OR_SECOND || second !in 0..MAX_MINUTE_OR_SECOND) {
            return null
        }

        val epochDays = daysFromCivil(year, month, day)
        val epochSeconds =
            epochDays * SECONDS_PER_DAY +
                hour * SECONDS_PER_HOUR +
                minute * SECONDS_PER_MINUTE +
                second
        return epochSeconds * MILLIS_PER_SECOND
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

    private fun daysInMonth(
        year: Int,
        month: Int,
    ): Int =
        when (month) {
            in THIRTY_ONE_DAY_MONTHS -> DAYS_31
            in THIRTY_DAY_MONTHS -> DAYS_30
            FEBRUARY -> if (isLeapYear(year)) DAYS_29 else DAYS_28
            else -> 0
        }

    private fun isLeapYear(year: Int): Boolean =
        (year % LEAP_YEAR_DIVISOR == 0 && year % CENTURY_DIVISOR != 0) || (year % YEARS_PER_ERA == 0)

    private fun daysFromCivil(
        year: Int,
        month: Int,
        day: Int,
    ): Long {
        val adjustedYear = if (month <= FEBRUARY) year - 1 else year
        val era = (if (adjustedYear >= 0) adjustedYear else adjustedYear - YEARS_PER_ERA + 1) / YEARS_PER_ERA
        val yearOfEra = adjustedYear - era * YEARS_PER_ERA
        val shiftedMonth = month + if (month > FEBRUARY) -MONTH_SHIFT_AFTER_FEB else MONTH_SHIFT_BEFORE_MAR
        val dayOfYear = (DAYS_COEFF * shiftedMonth + DAYS_OFFSET) / DAYS_DIVISOR + day - 1
        val dayOfEra = yearOfEra * DAYS_PER_YEAR + yearOfEra / LEAP_YEAR_DIVISOR - yearOfEra / CENTURY_DIVISOR + dayOfYear
        return era.toLong() * DAYS_PER_ERA + dayOfEra.toLong() - EPOCH_DAY_OFFSET
    }
}
