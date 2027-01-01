package zed.rainxch.core.domain.scheduling

data class DynamicSourceProfile(
    val sourceId: String,
    val maxConcurrent: Int = DEFAULT_MAX_CONCURRENT,
    val requestsPerWindow: Int = DEFAULT_REQUESTS_PER_WINDOW,
    val requestWindowMs: Long = DEFAULT_REQUEST_WINDOW_MS,
    val stepTimeoutMs: Long = DEFAULT_STEP_TIMEOUT_MS,
) {
    val sourceKey: String
        get() = "$SOURCE_PREFIX${sourceId.trim().lowercase()}"

    fun validationError(): String? {
        val trimmedId = sourceId.trim()
        return when {
            trimmedId.isEmpty() || trimmedId.length > MAX_SOURCE_ID_LENGTH -> "invalidSourceIdLength"
            !trimmedId.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' } -> "invalidSourceIdChars"
            maxConcurrent !in MIN_CONCURRENT..MAX_CONCURRENT -> "maxConcurrentOutOfRange"
            requestsPerWindow !in MIN_REQUESTS_PER_WINDOW..MAX_REQUESTS_PER_WINDOW -> "requestsPerWindowOutOfRange"
            requestWindowMs !in MIN_REQUEST_WINDOW_MS..MAX_REQUEST_WINDOW_MS -> "requestWindowMsOutOfRange"
            stepTimeoutMs !in MIN_STEP_TIMEOUT_MS..MAX_STEP_TIMEOUT_MS -> "stepTimeoutMsOutOfRange"
            else -> null
        }
    }

    companion object {
        const val SOURCE_PREFIX = "js:"
        const val MAX_SOURCE_ID_LENGTH = 64
        const val MIN_CONCURRENT = 1
        const val DEFAULT_MAX_CONCURRENT = 2
        const val MAX_CONCURRENT = 4
        const val MIN_REQUESTS_PER_WINDOW = 1
        const val DEFAULT_REQUESTS_PER_WINDOW = 30
        const val MAX_REQUESTS_PER_WINDOW = 120
        const val MIN_REQUEST_WINDOW_MS = 1_000L
        const val DEFAULT_REQUEST_WINDOW_MS = 60_000L
        const val MAX_REQUEST_WINDOW_MS = 3_600_000L
        const val MIN_STEP_TIMEOUT_MS = 1_000L
        const val DEFAULT_STEP_TIMEOUT_MS = 10_000L
        const val MAX_STEP_TIMEOUT_MS = 30_000L
    }
}
