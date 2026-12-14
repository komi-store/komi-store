package zed.rainxch.core.data.scheduling

import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.domain.scheduling.FailureCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class GatewayHttpExecutorTest {
    @Test
    fun unauthorizedForbiddenAndNotFoundAreTargetTerminal() {
        val unauthorized = GatewayHttpExecutor.defaultClassifyError(HttpStatusException(401, "Unauthorized"))
        assertEquals(AdapterSignal.TerminalKind.Unauthorized, assertIs<AdapterSignal.TargetTerminal>(unauthorized.first).kind)
        assertEquals(FailureCode.AuthRequired, unauthorized.second)

        val forbidden = GatewayHttpExecutor.defaultClassifyError(HttpStatusException(403, "Forbidden"))
        assertEquals(AdapterSignal.TerminalKind.Forbidden, assertIs<AdapterSignal.TargetTerminal>(forbidden.first).kind)
        assertEquals(FailureCode.AuthRequired, forbidden.second)

        val notFound = GatewayHttpExecutor.defaultClassifyError(HttpStatusException(404, "Not Found"))
        assertEquals(AdapterSignal.TerminalKind.TargetNotFound, assertIs<AdapterSignal.TargetTerminal>(notFound.first).kind)
        assertEquals(FailureCode.TargetNotFound, notFound.second)
    }

    @Test
    fun serverErrorStillClassifiesAsHardFail() {
        val failure = GatewayHttpExecutor.defaultClassifyError(HttpStatusException(500, "Internal Server Error"))
        assertEquals(AdapterSignal.HardFail("http500", isConnectivityError = false), failure.first)
        assertEquals(FailureCode.NetworkUnreachable, failure.second)
    }
}
