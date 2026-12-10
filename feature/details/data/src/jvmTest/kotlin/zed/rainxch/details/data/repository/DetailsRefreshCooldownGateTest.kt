package zed.rainxch.details.data.repository

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.error.RefreshError
import zed.rainxch.core.domain.model.error.RefreshException
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DetailsRefreshCooldownGateTest {
    private class StubGateway(
        private val onAdmit: (NetworkEgress, NetworkAttemptContext) -> NetworkGateway.Admission,
    ) : NetworkGateway {
        override val config = NetworkGatewayConfig()
        override val availabilitySignals = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        override val statusFlow = MutableStateFlow(GatewayUiStatus())
        override val networkGeneration = 0L

        val admitted = CopyOnWriteArrayList<Pair<NetworkEgress, NetworkAttemptContext>>()
        val released = AtomicInteger(0)

        override suspend fun admit(
            egress: NetworkEgress,
            context: NetworkAttemptContext,
        ): NetworkGateway.Admission {
            admitted += egress to context
            return onAdmit(egress, context)
        }

        override suspend fun release(lease: NetworkGateway.Lease) {
            released.incrementAndGet()
        }

        override suspend fun reportSignal(
            egress: NetworkEgress,
            signal: AdapterSignal,
            context: NetworkAttemptContext?,
        ) = Unit

        override suspend fun acquireAuthFreeze(
            scope: AuthFreezeLease.Scope,
            timeoutMs: Long,
        ): AuthFreezeLease = throw UnsupportedOperationException()

        override suspend fun onNetworkGenerationChanged() = Unit

        override suspend fun resetSoftState() = Unit

        override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = false
    }

    @Test
    fun monotonicGuardBlocksDuringFourSecondCooldownEvenIfClockMovesBackward() =
        runBlocking {
            val clock = AtomicLong(10_000L)
            val gate = DetailsRefreshCooldownGate(cooldownMs = 4_000L, clockNowMs = { clock.get() })

            gate.checkAllowed("acme/app")
            gate.recordTerminal("acme/app")

            clock.set(5_000L)
            val backwardErr = assertFailsWith<RefreshException> { gate.checkAllowed("acme/app") }
            assertEquals(RefreshError.COOLDOWN, backwardErr.kind)
            assertEquals(4L, backwardErr.retryAfterSeconds)

            clock.set(13_999L)
            val almostDoneErr = assertFailsWith<RefreshException> { gate.checkAllowed("acme/app") }
            assertEquals(RefreshError.COOLDOWN, almostDoneErr.kind)
            assertEquals(1L, almostDoneErr.retryAfterSeconds)

            clock.set(14_000L)
            gate.checkAllowed("acme/app")
        }

    @Test
    fun detailsGatewayHelperRoutesUserInitiatedRefreshThroughInteractiveUiAndPropagatesFailFast() {
        runBlocking {
            val nextLeaseId = AtomicLong(1L)
            val grantingGateway =
                StubGateway { _, _ ->
                    val ctor = NetworkGateway.Lease::class.java.getDeclaredConstructor(Long::class.javaPrimitiveType)
                    ctor.isAccessible = true
                    NetworkGateway.Admission.Grant(ctor.newInstance(nextLeaseId.getAndIncrement()))
                }
            val helper = DetailsGatewayHelper(gateway = grantingGateway, monotonicNowMs = { 1_000L })

            val res =
                helper.backend(operationId = "refresh", userInitiated = true) {
                    Result.success("refreshed")
                }
            assertEquals("refreshed", res.getOrThrow())
            assertEquals(1, grantingGateway.admitted.size)
            assertEquals(NetworkTrafficClass.InteractiveUi, grantingGateway.admitted[0].first.trafficClass)
            assertTrue(grantingGateway.admitted[0].second.userInitiated)
            assertEquals(1, grantingGateway.released.get())

            val deniedGateway =
                StubGateway { _, _ ->
                    NetworkGateway.Admission.FailFast(
                        code = FailureCode.AuthRequired,
                        reason = "anonDirectRestricted",
                    )
                }
            val deniedHelper = DetailsGatewayHelper(gateway = deniedGateway, monotonicNowMs = { 1_000L })
            val denied =
                assertFailsWith<GatewayAccessDeniedException> {
                    deniedHelper.github<String>(operationId = "repo-detail", userInitiated = true) {
                        Result.success("unreachable")
                    }
                }
            assertIs<GatewayAccessNotice.AuthRequired>(denied.notice)
        }
    }
}
