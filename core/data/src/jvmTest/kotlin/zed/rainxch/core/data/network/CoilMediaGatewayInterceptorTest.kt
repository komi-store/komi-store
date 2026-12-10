package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.scheduling.CredentialGenerationTracker
import zed.rainxch.core.data.scheduling.DataPoolKind
import zed.rainxch.core.data.scheduling.DefaultEgressCooldownSource
import zed.rainxch.core.data.scheduling.DefaultNetworkGateway
import zed.rainxch.core.data.scheduling.FakeHostTokenRepository
import zed.rainxch.core.data.scheduling.FakeMonotonicClock
import zed.rainxch.core.data.scheduling.FakeRateLimitRepository
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.scheduling.PoolBudget
import zed.rainxch.core.data.scheduling.RecordingDiagnosticReporter
import zed.rainxch.core.domain.scheduling.TaskDemand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

@Suppress("LongMethod")
class CoilMediaGatewayInterceptorTest {
    private fun createGateway(scope: CoroutineScope): DefaultNetworkGateway {
        val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
        val tracker = CredentialGenerationTracker(FakeTokenStore("gho_token"), FakeHostTokenRepository(), scope = null)
        val cooldownSource =
            DefaultEgressCooldownSource(
                rateLimitRepository = FakeRateLimitRepository(),
                credentialTracker = tracker,
                monotonicClock = clock,
                backendSnapshotProvider = { BackendRateLimitTracker.Snapshot() },
                scope = null,
            )
        return DefaultNetworkGateway(
            cooldownSource = cooldownSource,
            monotonicClock = clock,
            reporter = RecordingDiagnosticReporter(),
            scope = scope,
            initialConfig =
                NetworkGatewayConfig(
                    globalMaxConcurrent = 6,
                    poolBudgets =
                        mapOf(
                            DataPoolKind.InteractiveUi to PoolBudget(minGuaranteed = 2, maxTotal = 2),
                            DataPoolKind.MediaProbe to PoolBudget(minGuaranteed = 2, maxTotal = 2),
                        ),
                ),
        )
    }

    @Test
    fun coilRequestsUseMediaProbePoolReleaseOnStreamCloseAndNeverStarveInteractivePool() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val gateway = createGateway(scope)
            val heldInteractiveLeases = mutableListOf<NetworkGateway.Lease>()
            val mockBase =
                HttpClient(
                    MockEngine {
                        respond("image-bytes", HttpStatusCode.OK)
                    },
                )
            val provider = CoilHttpClientProvider.createForTesting(mockBase, gateway, scope)
            try {
                // Fill the InteractiveUi pool completely before running a Coil media fetch.
                repeat(2) { idx ->
                    val admission =
                        gateway.admit(
                            egress =
                                NetworkEgress(
                                    host = "ui-$idx.example.invalid",
                                    credentialGroup = "ui-group-$idx",
                                    source = NetworkSource.Browse,
                                    trafficClass = NetworkTrafficClass.InteractiveUi,
                                    sourceKey = "ui-source-$idx",
                                ),
                            context =
                                NetworkAttemptContext(
                                    operationId = "ui-$idx",
                                    owner = "HomeRepo",
                                    demand = TaskDemand.ForegroundNeeded,
                                ),
                        )
                    heldInteractiveLeases += assertIs<NetworkGateway.Admission.Grant>(admission).lease
                }
                val thirdUiAdmission =
                    gateway.admit(
                        egress =
                            NetworkEgress(
                                host = "ui-overflow.example.invalid",
                                credentialGroup = "ui-group-overflow",
                                source = NetworkSource.Browse,
                                trafficClass = NetworkTrafficClass.InteractiveUi,
                                sourceKey = "ui-source-overflow",
                            ),
                        context =
                            NetworkAttemptContext(
                                operationId = "ui-overflow",
                                owner = "HomeRepo",
                                demand = TaskDemand.ForegroundNeeded,
                            ),
                    )
                assertIs<NetworkGateway.Admission.WaitSignal>(thirdUiAdmission)

                var activeDuringBody = -1
                val body =
                    provider.client.prepareGet("https://avatars.githubusercontent.com/u/1").execute { response ->
                        activeDuringBody = gateway.activeCountForSource("media:avatars.githubusercontent.com")
                        response.bodyAsText()
                    }
                assertEquals("image-bytes", body)
                assertEquals(1, activeDuringBody)

                withTimeout(5_000L) {
                    while (gateway.activeCountForSource("media:avatars.githubusercontent.com") > 0) {
                        delay(10L)
                    }
                }
                assertEquals(0, gateway.activeCountForSource("media:avatars.githubusercontent.com"))
                assertEquals(1, gateway.activeCountForSource("ui-source-0"))
                assertEquals(1, gateway.activeCountForSource("ui-source-1"))
            } finally {
                heldInteractiveLeases.forEach { gateway.release(it) }
                provider.close()
                mockBase.close()
                scope.cancel()
            }
        }

    @Test
    fun viewportCancellationImmediatelyReleasesMediaLeaseAndReportsCleanCancelled() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val gateway = createGateway(scope)
            val requestEntered = CompletableDeferred<Unit>()
            val mockBase =
                HttpClient(
                    MockEngine {
                        requestEntered.complete(Unit)
                        delay(60_000L)
                        respond("never", HttpStatusCode.OK)
                    },
                )
            val provider = CoilHttpClientProvider.createForTesting(mockBase, gateway, scope)
            try {
                val job =
                    async {
                        provider.client.prepareGet("https://raw.githubusercontent.com/demo/icon.png").execute { response ->
                            response.bodyAsText()
                        }
                    }
                withTimeout(5_000L) { requestEntered.await() }
                assertEquals(1, gateway.activeCountForSource("media:raw.githubusercontent.com"))

                job.cancel()
                assertFailsWith<CancellationException> { job.await() }

                withTimeout(5_000L) {
                    while (gateway.activeCountForSource("media:raw.githubusercontent.com") > 0) {
                        delay(10L)
                    }
                }
                assertEquals(0, gateway.activeCountForSource("media:raw.githubusercontent.com"))
            } finally {
                provider.close()
                mockBase.close()
                scope.cancel()
            }
        }
}
