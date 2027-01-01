package zed.rainxch.core.data.scheduling

import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.domain.model.error.TokenValidationException
import zed.rainxch.core.domain.scheduling.FailureCode
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class AuthControlSignalClassifierTest {
    @Test
    fun oauth_protocol_rejections_are_terminal_and_slow_down_is_rate_limited() {
        listOf(
            "authorization_pending",
            "expired_token",
            "access_denied",
            "invalid_grant",
        ).forEach { code ->
            val signal = assertIs<AdapterSignal.TargetTerminal>(AuthControlSignalClassifier.classifyProtocolError(code))
            assertEquals(AdapterSignal.TerminalKind.Unauthorized, signal.kind)
        }
        assertEquals(AdapterSignal.RateLimited(), AuthControlSignalClassifier.classifyProtocolError("slow_down"))
        assertNull(AuthControlSignalClassifier.classifyProtocolError(null))
    }

    @Test
    fun credential_statuses_are_terminal_and_429_keeps_rate_limit_metadata() {
        assertEquals(
            AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized),
            AuthControlSignalClassifier.classifyHttpStatus(400),
        )
        assertEquals(
            AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized),
            AuthControlSignalClassifier.classifyHttpStatus(401),
        )
        assertEquals(
            AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Forbidden),
            AuthControlSignalClassifier.classifyHttpStatus(403),
        )
        assertEquals(
            AdapterSignal.RateLimited(
                retryAfterHeader = "7",
                retryAfterSeconds = 7L,
                resetEpochSeconds = 1_700_000_000L,
                httpDateHeader = "Wed, 01 Jan 2025 00:00:00 GMT",
            ),
            AuthControlSignalClassifier.classifyHttpStatus(
                statusCode = 429,
                retryAfterHeader = "7",
                retryAfterSeconds = 7L,
                resetEpochSeconds = 1_700_000_000L,
                httpDateHeader = "Wed, 01 Jan 2025 00:00:00 GMT",
            ),
        )
        assertEquals(
            AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized),
            AuthControlSignalClassifier.classifyCredentialRejection(),
        )
    }

    @Test
    fun server_errors_and_real_network_errors_are_hard_failures() {
        assertEquals(
            AdapterSignal.HardFail("http500", isConnectivityError = false),
            AuthControlSignalClassifier.classifyHttpStatus(500),
        )
        assertEquals(
            AdapterSignal.HardFail("http503", isConnectivityError = false),
            AuthControlSignalClassifier.classifyHttpStatus(503),
        )
        assertEquals(
            AdapterSignal.HardFail("IOException", isConnectivityError = true) to FailureCode.NetworkUnreachable,
            AuthControlSignalClassifier.classifyThrowable(IOException("connection reset")),
        )
        assertEquals(
            AdapterSignal.HardFail("IOException", isConnectivityError = true) to FailureCode.NetworkUnreachable,
            AuthControlSignalClassifier.classifyThrowable(TokenValidationException.Unreachable(IOException("down"))),
        )
    }

    @Test
    fun token_validation_and_failed_result_errors_share_the_same_mapping() {
        assertEquals(
            AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized) to FailureCode.AuthRequired,
            AuthControlSignalClassifier.classifyThrowable(TokenValidationException.HttpStatus(401)),
        )
        assertEquals(
            AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Forbidden) to FailureCode.AuthRequired,
            AuthControlSignalClassifier.classifyThrowable(TokenValidationException.HttpStatus(403)),
        )
        assertEquals(
            AdapterSignal.RateLimited(
                retryAfterHeader = "5",
                retryAfterSeconds = 5L,
            ) to FailureCode.CooldownActive,
            AuthControlSignalClassifier.classifyThrowable(
                TokenValidationException.HttpStatus(
                    status = 429,
                    retryAfterHeader = "5",
                    retryAfterSeconds = 5L,
                ),
            ),
        )
        assertEquals(
            AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized) to FailureCode.AuthRequired,
            AuthControlSignalClassifier.classifyThrowable(
                IllegalStateException("authorization_pending: waiting for user"),
            ),
        )
        assertEquals(
            AdapterSignal.HardFail("http500", isConnectivityError = false) to FailureCode.NetworkUnreachable,
            AuthControlSignalClassifier.classifyThrowable(IllegalStateException("GitHub access_token HTTP 500")),
        )
        assertEquals(
            AdapterSignal.RateLimited() to FailureCode.CooldownActive,
            AuthControlSignalClassifier.classifyThrowable(
                IllegalStateException("Backend device/poll HTTP 429 Too Many Requests"),
            ),
        )
        assertEquals(
            AdapterSignal.RateLimited() to FailureCode.CooldownActive,
            AuthControlSignalClassifier.classifyThrowable(IllegalStateException("slow_down: increase interval")),
        )
        assertEquals(
            AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized) to FailureCode.AuthRequired,
            AuthControlSignalClassifier.classifyFailedResult(
                Result.failure<Any>(IllegalStateException("expired_token: device code expired")),
            ),
        )
        assertNull(AuthControlSignalClassifier.classifyFailedResult(Result.success<Any>("ok")))
    }
}
