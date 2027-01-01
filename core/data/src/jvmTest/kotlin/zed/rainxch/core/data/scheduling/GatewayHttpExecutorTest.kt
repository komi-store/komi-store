package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import java.io.EOFException
import java.io.IOException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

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

    @Test
    fun every_io_error_counts_as_a_connection_problem() {
        val ioErrors = listOf(UnknownHostException("api.github.com"), EOFException(), SSLException("reset"), IOException())
        for (error in ioErrors) {
            val signals =
                listOf(
                    GatewayHttpExecutor.defaultClassifyError(error).first,
                    GatewayNetworkRunner.classifyThrowableSignal(error),
                    AuthControlSignalClassifier.classifyThrowable(error).first,
                )
            for (signal in signals) assertTrue(assertIs<AdapterSignal.HardFail>(signal).isConnectivityError, "$error")
        }
        val other = GatewayNetworkRunner.classifyThrowableSignal(IllegalStateException("parser"))
        assertFalse(assertIs<AdapterSignal.HardFail>(other).isConnectivityError)
    }

    @Test
    fun queued_cancellation_does_not_report_a_host_signal() =
        runBlocking {
            val gateway = ControlledGateway()
            val executor = GatewayHttpExecutor(gateway)
            val job =
                launch {
                    executor.execute(EGRESS, CONTEXT) { "never" }
                }
            withTimeout(2_000L) { gateway.admitEntered.await() }
            job.cancel()
            job.join()
            assertTrue(gateway.events.isEmpty(), "waiting-stage cancellation must not report CleanCancelled: ${gateway.events}")
        }

    @Test
    fun granted_cancellation_reports_clean_cancelled_after_release_and_success_reports_after_release() =
        runBlocking {
            val cancelGateway = ControlledGateway()
            cancelGateway.admitGate.complete(Unit)
            val entered = CompletableDeferred<Unit>()
            val executor = GatewayHttpExecutor(cancelGateway)
            val job =
                launch {
                    executor.execute(EGRESS, CONTEXT) {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
            withTimeout(2_000L) { entered.await() }
            job.cancel()
            job.join()
            assertEquals("release", cancelGateway.events.first())
            assertEquals(1, cancelGateway.signals.size)
            val terminal = assertIs<AdapterSignal.TargetTerminal>(cancelGateway.signals.single())
            assertEquals(AdapterSignal.TerminalKind.CleanCancelled, terminal.kind)

            val successGateway = ControlledGateway()
            successGateway.admitGate.complete(Unit)
            val outcome = GatewayHttpExecutor(successGateway).execute(EGRESS, CONTEXT) { "ok" }
            assertEquals(GatewayHttpExecutor.Execution.Completed("ok"), outcome)
            assertEquals(listOf("release", "signal:${AdapterSignal.Ok}"), successGateway.events)
        }

    private class ControlledGateway : NetworkGateway {
        override val config = NetworkGatewayConfig()
        override val availabilitySignals = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        override val statusFlow = MutableStateFlow(GatewayUiStatus())
        override val networkGeneration = 0L

        val admitEntered = CompletableDeferred<Unit>()
        val admitGate = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val signals = mutableListOf<AdapterSignal>()

        override suspend fun admit(
            egress: NetworkEgress,
            context: NetworkAttemptContext,
        ): NetworkGateway.Admission {
            admitEntered.complete(Unit)
            admitGate.await()
            return NetworkGateway.Admission.Grant(NetworkGateway.Lease(1))
        }

        override suspend fun release(lease: NetworkGateway.Lease) {
            events += "release"
        }

        override suspend fun reportSignal(
            egress: NetworkEgress,
            signal: AdapterSignal,
            context: NetworkAttemptContext?,
        ) {
            events += "signal:$signal"
            signals += signal
        }

        override suspend fun acquireAuthFreeze(
            scope: AuthFreezeLease.Scope,
            timeoutMs: Long,
        ): AuthFreezeLease = throw UnsupportedOperationException()

        override suspend fun onNetworkGenerationChanged() = Unit

        override suspend fun resetSoftState() = Unit

        override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = false
    }

    private companion object {
        val EGRESS =
            NetworkEgress(
                host = "executor.example",
                credentialGroup = "g:executor",
                trafficClass = NetworkTrafficClass.InteractiveUi,
                source = NetworkSource.Browse,
            )
        val CONTEXT = NetworkAttemptContext(operationId = "executor-op", owner = "tests")
    }
}
