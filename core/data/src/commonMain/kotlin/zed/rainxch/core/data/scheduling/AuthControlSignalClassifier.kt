package zed.rainxch.core.data.scheduling

import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.util.network.UnresolvedAddressException
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.domain.model.error.TokenValidationException
import zed.rainxch.core.domain.scheduling.FailureCode

// Shared AdapterSignal classification for AuthControl traffic. OAuth protocol rejections and
// credential rejections are terminal (zero channel penalty); 429/slow_down only create the
// per-host auth-group cooldown; only 5xx and real connection/timeout failures are HardFail.
//
// Batch B callers can feed feature-specific auth errors into this mapping:
// - BackendHttpException -> classifyHttpStatus(error.statusCode)
// - PatValidation.Rejected -> classifyCredentialRejection()
// - device-flow error JSON -> classifyProtocolError(errorCode)
// - failed Result -> classifyThrowable(exception) or classifyProtocolError(...)
@Suppress("TooManyFunctions")
object AuthControlSignalClassifier {
    private const val HTTP_BAD_REQUEST = 400
    private const val HTTP_UNAUTHORIZED = 401
    private const val HTTP_FORBIDDEN = 403
    private const val HTTP_NOT_FOUND = 404
    private const val HTTP_GONE = 410
    private const val HTTP_TOO_MANY_REQUESTS = 429
    private const val HTTP_CLIENT_ERROR_MIN = 400
    private const val HTTP_CLIENT_ERROR_MAX = 499
    private const val HTTP_SERVER_ERROR_MIN = 500
    private const val HTTP_SERVER_ERROR_MAX = 599
    private val httpStatusInMessage = Regex("""\bHTTP\s+(\d{3})\b""", RegexOption.IGNORE_CASE)

    private const val PROTOCOL_SLOW_DOWN = "slow_down"
    private val protocolTerminalMarkers =
        listOf(
            "authorization_pending",
            "expired_token",
            "access_denied",
            "invalid_grant",
            "invalid_client",
            "invalid_request",
            "unsupported_grant_type",
            "incorrect_client_credentials",
            "incorrect_device_code",
            "bad_verification_code",
            "device_flow_disabled",
        )

    // Returns null only when there is no protocol error code to classify.
    fun classifyProtocolError(
        errorCode: String?,
        retryAfterHeader: String? = null,
        retryAfterSeconds: Long? = null,
        resetEpochSeconds: Long? = null,
        httpDateHeader: String? = null,
    ): AdapterSignal? {
        val normalized = errorCode?.trim()?.lowercase().orEmpty()
        if (normalized.isEmpty()) return null
        return if (normalized == PROTOCOL_SLOW_DOWN) {
            AdapterSignal.RateLimited(
                retryAfterHeader = retryAfterHeader,
                retryAfterSeconds = retryAfterSeconds,
                resetEpochSeconds = resetEpochSeconds,
                httpDateHeader = httpDateHeader,
            )
        } else {
            AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized)
        }
    }

    fun classifyCredentialRejection(): AdapterSignal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized)

    fun classifyCredentialRejection(statusCode: Int): AdapterSignal = classifyHttpStatus(statusCode)

    fun classifyHttpStatus(
        statusCode: Int,
        retryAfterHeader: String? = null,
        retryAfterSeconds: Long? = null,
        resetEpochSeconds: Long? = null,
        httpDateHeader: String? = null,
    ): AdapterSignal =
        when {
            statusCode == HTTP_TOO_MANY_REQUESTS -> {
                AdapterSignal.RateLimited(
                    retryAfterHeader = retryAfterHeader,
                    retryAfterSeconds = retryAfterSeconds,
                    resetEpochSeconds = resetEpochSeconds,
                    httpDateHeader = httpDateHeader,
                )
            }

            statusCode == HTTP_FORBIDDEN -> {
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Forbidden)
            }

            statusCode == HTTP_NOT_FOUND || statusCode == HTTP_GONE -> {
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.TargetNotFound)
            }

            statusCode in HTTP_CLIENT_ERROR_MIN..HTTP_CLIENT_ERROR_MAX -> {
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized)
            }

            statusCode in HTTP_SERVER_ERROR_MIN..HTTP_SERVER_ERROR_MAX -> {
                AdapterSignal.HardFail(reason = "http$statusCode", isConnectivityError = false)
            }

            else -> {
                AdapterSignal.SoftGlitch("http$statusCode")
            }
        }

    fun classifyHttpStatus(error: HttpStatusException): AdapterSignal =
        classifyHttpStatus(
            statusCode = error.statusCode,
            retryAfterHeader = error.retryAfterHeader,
            retryAfterSeconds = error.retryAfterSeconds,
            resetEpochSeconds = error.resetEpochSeconds,
            httpDateHeader = error.httpDateHeader,
        )

    @Suppress("ReturnCount")
    fun classifyThrowable(error: Throwable): Pair<AdapterSignal, FailureCode> {
        when (error) {
            is HttpStatusException -> {
                return classifyHttpStatus(error) to failureCodeForStatus(error.statusCode)
            }

            is TokenValidationException.HttpStatus -> {
                return classifyHttpStatus(
                    statusCode = error.status,
                    retryAfterHeader = error.retryAfterHeader,
                    retryAfterSeconds = error.retryAfterSeconds,
                    resetEpochSeconds = error.resetEpochSeconds,
                    httpDateHeader = error.httpDateHeader,
                ) to failureCodeForStatus(error.status)
            }

            is TokenValidationException.Unreachable -> {
                val connectivity = error.cause?.let(::isConnectivityThrowable) == true
                return AdapterSignal.HardFail(
                    reason =
                        error.cause
                            ?.let { it::class.simpleName }
                            .orEmpty()
                            .ifEmpty { "unreachable" },
                    isConnectivityError = connectivity,
                ) to FailureCode.NetworkUnreachable
            }

            else -> {
                val embeddedStatus = extractHttpStatus(error.message)
                if (embeddedStatus != null) {
                    return classifyHttpStatus(embeddedStatus) to failureCodeForStatus(embeddedStatus)
                }
                val protocol = classifyProtocolMessage(error.message)
                if (protocol != null) {
                    val code =
                        if (protocol is AdapterSignal.RateLimited) {
                            FailureCode.CooldownActive
                        } else {
                            FailureCode.AuthRequired
                        }
                    return protocol to code
                }
                val connectivity = isConnectivityThrowable(error)
                val reason = error::class.simpleName.orEmpty().ifEmpty { "authError" }
                return AdapterSignal.HardFail(reason = reason, isConnectivityError = connectivity) to
                    FailureCode.NetworkUnreachable
            }
        }
    }

    fun classifyFailedResult(result: Result<*>?): Pair<AdapterSignal, FailureCode>? {
        val error = result?.exceptionOrNull() ?: return null
        return classifyThrowable(error)
    }

    @Suppress("ReturnCount")
    private fun classifyProtocolMessage(message: String?): AdapterSignal? {
        val normalized = message?.lowercase().orEmpty()
        if (normalized.isEmpty()) return null
        if (PROTOCOL_SLOW_DOWN in normalized) return AdapterSignal.RateLimited()
        if (protocolTerminalMarkers.any { it in normalized }) {
            return AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized)
        }
        return null
    }

    @Suppress("ReturnCount")
    private fun extractHttpStatus(message: String?): Int? {
        if (message.isNullOrEmpty()) return null
        val status =
            httpStatusInMessage
                .find(message)
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull() ?: return null
        return status.takeIf { it in HTTP_CLIENT_ERROR_MIN..HTTP_SERVER_ERROR_MAX }
    }

    private fun failureCodeForStatus(statusCode: Int): FailureCode =
        when {
            statusCode == HTTP_TOO_MANY_REQUESTS -> FailureCode.CooldownActive
            statusCode in HTTP_CLIENT_ERROR_MIN..HTTP_CLIENT_ERROR_MAX -> FailureCode.AuthRequired
            else -> FailureCode.NetworkUnreachable
        }

    private fun isConnectivityThrowable(error: Throwable): Boolean {
        if (error is HttpRequestTimeoutException || error is UnresolvedAddressException) return true
        val name = error::class.simpleName.orEmpty()
        return name.contains("IOException") ||
            name.contains("Socket") ||
            name.contains("Timeout") ||
            name.contains("Connect")
    }

    // Kept for callers that need a single check for the two credential status families.
    fun isCredentialRejectionStatus(statusCode: Int): Boolean =
        statusCode == HTTP_BAD_REQUEST ||
            statusCode == HTTP_UNAUTHORIZED ||
            statusCode == HTTP_FORBIDDEN
}
