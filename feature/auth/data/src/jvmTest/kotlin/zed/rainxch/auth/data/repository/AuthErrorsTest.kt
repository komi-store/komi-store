package zed.rainxch.auth.data.repository

import zed.rainxch.auth.data.network.BackendHttpException
import zed.rainxch.auth.data.network.OAuthProtocolException
import zed.rainxch.auth.data.network.PatValidation
import zed.rainxch.auth.domain.repository.AuthException
import zed.rainxch.auth.domain.repository.RejectedKind
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthControlSignalClassifier
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame

class AuthErrorsTest {
    @Test
    fun a_refused_proxy_connection_is_unreachable() {
        val cause = ConnectException("Failed to connect to /127.0.0.1:8898")

        val error = cause.toAuthException()

        assertIs<AuthException.Unreachable>(error)
        assertSame(cause, error.cause)
    }

    @Test
    fun a_socket_timeout_is_unreachable() {
        assertIs<AuthException.Unreachable>(SocketTimeoutException("Read timed out").toAuthException())
    }

    @Test
    fun a_backend_server_error_is_unreachable() {
        assertIs<AuthException.Unreachable>(BackendHttpException(503, "device/start HTTP 503").toAuthException())
    }

    @Test
    fun a_backend_429_is_rate_limited() {
        assertIs<AuthException.RateLimited>(BackendHttpException(429, "device/start HTTP 429").toAuthException())
    }

    @Test
    fun other_backend_answers_are_failures() {
        assertIs<AuthException.Failed>(BackendHttpException(404, "oauth/handoff HTTP 404").toAuthException())
    }

    @Test
    fun an_unexpected_body_is_a_failure() {
        assertIs<AuthException.Failed>(IllegalStateException("Unexpected response from GitHub: <html>").toAuthException())
    }

    @Test
    fun an_auth_exception_passes_through_unchanged() {
        val denied = AuthException.Denied()

        assertSame(denied, denied.toAuthException())
    }

    @Test
    fun oauth_protocol_errors_keep_their_specific_auth_business_type() {
        assertIs<AuthException.Denied>(OAuthProtocolException("access_denied").toAuthException())
        assertIs<AuthException.CodeExpired>(OAuthProtocolException("expired_token").toAuthException())
        assertIs<AuthException.RateLimited>(OAuthProtocolException("slow_down").toAuthException())
        assertIs<AuthException.Denied>(OAuthProtocolException("invalid_grant").toAuthException())
        assertIs<AuthException.Failed>(OAuthProtocolException("authorization_pending").toAuthException())
    }

    @Test
    fun classified_http_failures_map_to_existing_ui_auth_types() {
        val denied =
            BackendHttpException(
                statusCode = 401,
                message = "unauthorized",
                signal = AuthControlSignalClassifier.classifyHttpStatus(401),
            )
        assertIs<AuthException.Denied>(denied.toAuthException())

        val limited =
            BackendHttpException(
                statusCode = 429,
                message = "rate limited",
                signal = AuthControlSignalClassifier.classifyHttpStatus(429),
            )
        assertIs<AuthException.RateLimited>(limited.toAuthException())

        val server =
            BackendHttpException(
                statusCode = 503,
                message = "unavailable",
                signal = AuthControlSignalClassifier.classifyHttpStatus(503),
            )
        assertIs<AuthException.Unreachable>(server.toAuthException())
    }

    @Test
    fun pat_validation_carries_classifier_signals_without_losing_existing_variants() {
        val rejected = PatValidation.Rejected(RejectedKind.BadCredentials)
        assertIs<AdapterSignal.TargetTerminal>(rejected.signal)

        val limited =
            PatValidation.Unreachable(
                reason = "HTTP 429",
                signal = AuthControlSignalClassifier.classifyHttpStatus(429),
            )
        assertIs<AdapterSignal.RateLimited>(limited.signal)
    }
}
