package zed.rainxch.auth.data.network

import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthControlSignalClassifier
import zed.rainxch.core.domain.scheduling.FailureCode

internal fun classifyAuthHttpResponse(
    statusCode: Int,
    headers: Headers,
): AdapterSignal =
    AuthControlSignalClassifier.classifyHttpStatus(
        statusCode = statusCode,
        retryAfterHeader = headers[HttpHeaders.RetryAfter],
        retryAfterSeconds = headers[HttpHeaders.RetryAfter]?.toLongOrNull(),
        resetEpochSeconds = headers["X-RateLimit-Reset"]?.toLongOrNull(),
        httpDateHeader = headers[HttpHeaders.Date],
    )

internal fun authSignalForThrowable(error: Throwable): AdapterSignal =
    when (error) {
        is OAuthProtocolException -> {
            AuthControlSignalClassifier.classifyProtocolError(error.errorCode)
        }

        is BackendHttpException -> {
            error.signal ?: AuthControlSignalClassifier.classifyHttpStatus(error.statusCode)
        }

        is HttpStatusException -> {
            AuthControlSignalClassifier.classifyHttpStatus(error)
        }

        else -> {
            AuthControlSignalClassifier.classifyThrowable(error).first
        }
    } ?: AdapterSignal.SoftGlitch("authError")

internal fun authFailureCodeFor(signal: AdapterSignal): FailureCode =
    when (signal) {
        is AdapterSignal.RateLimited -> {
            FailureCode.CooldownActive
        }

        is AdapterSignal.TargetTerminal -> {
            FailureCode.AuthRequired
        }

        is AdapterSignal.HardFail -> {
            FailureCode.NetworkUnreachable
        }

        else -> {
            FailureCode.Unexpected
        }
    }

internal fun classifyAuthError(error: Throwable): Pair<AdapterSignal, FailureCode> {
    val signal = authSignalForThrowable(error)
    return signal to authFailureCodeFor(signal)
}

internal fun authResultSignal(result: Result<*>): AdapterSignal =
    result.exceptionOrNull()?.let(::authSignalForThrowable) ?: AdapterSignal.Ok
