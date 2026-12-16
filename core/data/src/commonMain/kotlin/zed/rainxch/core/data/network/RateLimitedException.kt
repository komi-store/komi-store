package zed.rainxch.core.data.network

class RateLimitedException(
    val retryAfterSeconds: Long? = null,
    val resetEpochSeconds: Long? = null,
    val limit: Int? = null,
    val httpDateHeader: String? = null,
    val retryAfterHeader: String? = null,
) : Exception("Rate limited by backend (429)")
