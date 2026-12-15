package zed.rainxch.core.domain.model.error

sealed class TokenValidationException(
    cause: Throwable? = null,
) : Exception(cause) {
    class HttpStatus(
        val status: Int,
        val retryAfterHeader: String? = null,
        val retryAfterSeconds: Long? = null,
        val resetEpochSeconds: Long? = null,
        val httpDateHeader: String? = null,
    ) : TokenValidationException()

    class Unreachable(
        cause: Throwable,
    ) : TokenValidationException(cause)
}
