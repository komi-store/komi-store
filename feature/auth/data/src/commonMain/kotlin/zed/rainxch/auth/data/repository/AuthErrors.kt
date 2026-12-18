package zed.rainxch.auth.data.repository

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import zed.rainxch.auth.data.network.BackendHttpException
import zed.rainxch.auth.data.network.OAuthProtocolException
import zed.rainxch.auth.data.network.authSignalForThrowable
import zed.rainxch.auth.domain.repository.AuthException
import zed.rainxch.core.data.scheduling.AdapterSignal
import java.io.IOException

private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_BAD_REQUEST = 400
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private val HTTP_SERVER_ERRORS = 500..599

@Suppress("CyclomaticComplexMethod")
internal fun Throwable.toAuthException(): AuthException =
    when {
        this is AuthException -> {
            this
        }

        this is OAuthProtocolException -> {
            val code = normalizedCode
            when {
                code == "access_denied" -> {
                    AuthException.Denied()
                }

                code == "expired_token" ||
                    code == "expired_device_code" ||
                    code == "token_expired" -> {
                    AuthException.CodeExpired()
                }

                code == "slow_down" -> {
                    AuthException.RateLimited(this)
                }

                code == "authorization_pending" -> {
                    AuthException.Failed(this)
                }

                else -> {
                    when (authSignalForThrowable(this)) {
                        is AdapterSignal.TargetTerminal -> AuthException.Denied()
                        is AdapterSignal.RateLimited -> AuthException.RateLimited(this)
                        is AdapterSignal.HardFail -> AuthException.Unreachable(this)
                        else -> AuthException.Failed(this)
                    }
                }
            }
        }

        this is BackendHttpException && signal != null -> {
            when (signal) {
                is AdapterSignal.TargetTerminal -> AuthException.Denied()
                is AdapterSignal.RateLimited -> AuthException.RateLimited(this)
                is AdapterSignal.HardFail -> AuthException.Unreachable(this)
                else -> AuthException.Failed(this)
            }
        }

        this is BackendHttpException && statusCode in setOf(HTTP_BAD_REQUEST, HTTP_UNAUTHORIZED, HTTP_FORBIDDEN) -> {
            AuthException.Denied()
        }

        this is BackendHttpException && statusCode == HTTP_TOO_MANY_REQUESTS -> {
            AuthException.RateLimited(this)
        }

        this is IOException || isAuthInfrastructureError() -> {
            AuthException.Unreachable(this)
        }

        else -> {
            AuthException.Failed(this)
        }
    }

internal fun Throwable.isAuthInfrastructureError(): Boolean =
    when (this) {
        is HttpRequestTimeoutException,
        is SocketTimeoutException,
        is ConnectTimeoutException,
        -> true

        is BackendHttpException -> statusCode in HTTP_SERVER_ERRORS

        else -> isNetworkError((message ?: "").lowercase())
    }

internal fun isNetworkError(errorMsg: String): Boolean =
    errorMsg.contains("unable to resolve") ||
        errorMsg.contains("no address") ||
        errorMsg.contains("failed to connect") ||
        errorMsg.contains("connection refused") ||
        errorMsg.contains("network is unreachable") ||
        errorMsg.contains("timeout") ||
        errorMsg.contains("timed out") ||
        errorMsg.contains("connection reset") ||
        errorMsg.contains("broken pipe") ||
        errorMsg.contains("host unreachable") ||
        errorMsg.contains("network error")
