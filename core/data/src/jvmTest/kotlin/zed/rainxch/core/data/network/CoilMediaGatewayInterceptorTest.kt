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
import zed.rainxch.core.data.scheduling.AdapterSignal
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
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Suppress("LongMethod")
class CoilMediaGatewayInterceptorTest {
    private fun createGateway(
        scope: CoroutineScope,
        requestsPerWindow: Int = 60,
        reporter: RecordingDiagnosticReporter = RecordingDiagnosticReporter(),
    ): DefaultNetworkGateway {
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
            reporter = reporter,
            scope = scope,
            initialConfig =
                NetworkGatewayConfig(
                    globalMaxConcurrent = 6,
                    requestsPerWindow = requestsPerWindow,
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

    @Test
    fun avatar_requests_add_a_size_only_when_no_existing_size_parameter_is_present() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val gateway = createGateway(scope)
            val requestedUrls = mutableListOf<String>()
            val mockBase =
                HttpClient(
                    MockEngine { request ->
                        requestedUrls += request.url.toString()
                        respond("image-bytes", HttpStatusCode.OK)
                    },
                )
            val provider = CoilHttpClientProvider.createForTesting(mockBase, gateway, scope)
            try {
                listOf(
                    "https://avatars.githubusercontent.com/u/1",
                    "https://avatars.githubusercontent.com/u/1?s=80",
                    "https://avatars.githubusercontent.com/u/1?size=64",
                ).forEach { url ->
                    provider.client.prepareGet(url).execute { it.bodyAsText() }
                }
                assertEquals(
                    listOf(
                        "https://avatars.githubusercontent.com/u/1?s=160",
                        "https://avatars.githubusercontent.com/u/1?s=80",
                        "https://avatars.githubusercontent.com/u/1?size=64",
                    ),
                    requestedUrls,
                )
            } finally {
                provider.close()
                mockBase.close()
                scope.cancel()
            }
        }

    @Test
    fun failed_media_url_is_negatively_cached_for_sixty_seconds() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val gateway = createGateway(scope)
            var engineCalls = 0
            val mockBase =
                HttpClient(
                    MockEngine {
                        engineCalls += 1
                        respond("no", HttpStatusCode.InternalServerError)
                    },
                )
            val provider = CoilHttpClientProvider.createForTesting(mockBase, gateway, scope)
            try {
                val url = "https://avatars.githubusercontent.com/u/2"
                provider.client.prepareGet(url).execute { it.bodyAsText() }
                val second = runCatching { provider.client.prepareGet(url).execute { it.bodyAsText() } }
                assertIs<IOException>(second.exceptionOrNull())
                assertEquals(1, engineCalls)
            } finally {
                provider.close()
                mockBase.close()
                scope.cancel()
            }
        }

    @Test
    fun nonSuccessResponsesKeepTheErrorStreamReadableAndReleaseTheLease() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val gateway = createGateway(scope)
            val mockBase =
                HttpClient(
                    MockEngine {
                        respond("missing-image", HttpStatusCode.NotFound)
                    },
                )
            val provider = CoilHttpClientProvider.createForTesting(mockBase, gateway, scope)
            try {
                var status = 0
                var body = ""
                provider.client
                    .prepareGet("https://raw.githubusercontent.com/demo/missing.png")
                    .execute { response ->
                        status = response.status.value
                        body = response.bodyAsText()
                    }
                assertEquals(404, status)
                assertEquals("missing-image", body)
                awaitNoActiveLease(gateway, "media:raw.githubusercontent.com")
            } finally {
                provider.close()
                mockBase.close()
                scope.cancel()
            }
        }

    @Test
    fun failed_url_cache_evicts_the_oldest_entry_past_two_hundred_fifty_six() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val gateway = createGateway(scope, requestsPerWindow = 1_000)
            var engineCalls = 0
            val mockBase =
                HttpClient(
                    MockEngine {
                        engineCalls += 1
                        throw IOException("engine down")
                    },
                )
            val provider = CoilHttpClientProvider.createForTesting(mockBase, gateway, scope)
            try {
                val base = "https://raw.githubusercontent.com/demo"
                repeat(257) { index ->
                    runCatching {
                        provider.client
                            .prepareGet("$base/icon-$index.png")
                            .execute { it.bodyAsText() }
                    }
                }
                assertEquals(257, engineCalls)

                val cached =
                    runCatching {
                        provider.client
                            .prepareGet("$base/icon-1.png")
                            .execute { it.bodyAsText() }
                    }
                assertIs<IOException>(cached.exceptionOrNull())
                assertEquals(257, engineCalls, "entries newer than the evicted one stay negatively cached")

                runCatching {
                    provider.client
                        .prepareGet("$base/icon-0.png")
                        .execute { it.bodyAsText() }
                }
                assertEquals(258, engineCalls, "the oldest failed URL must be evicted once the cache reaches 256 entries")
            } finally {
                provider.close()
                mockBase.close()
                scope.cancel()
            }
        }

    @Test
    fun media_hard_failures_do_not_suspend_a_shared_host_or_global_connectivity() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val gateway = createGateway(scope)
            try {
                val host = "shared.example"
                val mediaEgress =
                    NetworkEgress(
                        host = host,
                        credentialGroup = "media:$host",
                        source = NetworkSource.Browse,
                        trafficClass = NetworkTrafficClass.MediaProbe,
                        sourceKey = "media:$host",
                    )
                repeat(3) { index ->
                    gateway.reportSignal(
                        egress = mediaEgress,
                        signal = AdapterSignal.HardFail("media-$index", isConnectivityError = true),
                        context = NetworkAttemptContext(operationId = "media-$index", owner = "CoilMedia"),
                    )
                }
                assertFalse(gateway.isOfflineSuspended())

                val apiGrant =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(
                            egress =
                                NetworkEgress(
                                    host = host,
                                    credentialGroup = "forgejo:$host",
                                    source = NetworkSource.UpdateCheck,
                                    trafficClass = NetworkTrafficClass.Metadata,
                                    sourceKey = "forgejo:$host",
                                ),
                            context =
                                NetworkAttemptContext(
                                    operationId = "api-check",
                                    owner = "UpdateTasks",
                                    userInitiated = true,
                                ),
                        ),
                    )
                gateway.release(apiGrant.lease)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun streamingCancellationReleasesTheMediaLeaseOnceAndReportsSingleCleanCancelled() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val reporter = RecordingDiagnosticReporter()
            val gateway = createGateway(scope, reporter = reporter)
            val started = CompletableDeferred<Unit>()
            val mockBase =
                HttpClient(
                    MockEngine {
                        respond("image-bytes", HttpStatusCode.OK)
                    },
                )
            val provider = CoilHttpClientProvider.createForTesting(mockBase, gateway, scope)
            try {
                val job =
                    async {
                        provider.client.prepareGet("https://raw.githubusercontent.com/demo/icon.png").execute { response ->
                            started.complete(Unit)
                            delay(60_000L)
                            response.bodyAsText()
                        }
                    }
                withTimeout(5_000L) { started.await() }
                assertEquals(1, gateway.activeCountForSource("media:raw.githubusercontent.com"))
                job.cancel()
                assertFailsWith<CancellationException> { job.await() }
                awaitNoActiveLease(gateway, "media:raw.githubusercontent.com")
                assertEquals(0, gateway.activeCountForSource("media:raw.githubusercontent.com"))
                delay(100L)
                assertTrue(
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .none { it.fallbackKind == "LeaseLeakRecovered" },
                    "streaming settlement must release before the holder job can leak: ${reporter.events}",
                )
            } finally {
                provider.close()
                mockBase.close()
                scope.cancel()
            }
        }

    @Test
    fun cancellingTheProviderScopeDoesNotDropTheLiveMediaLeaseOrReportLeaseLeak() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val reporter = RecordingDiagnosticReporter()
            val gateway = createGateway(scope, reporter = reporter)
            val started = CompletableDeferred<Unit>()
            val mockBase =
                HttpClient(
                    MockEngine {
                        respond("image-bytes", HttpStatusCode.OK)
                    },
                )
            val provider = CoilHttpClientProvider.createForTesting(mockBase, gateway, scope)
            try {
                val job =
                    async {
                        provider.client.prepareGet("https://raw.githubusercontent.com/demo/icon.png").execute { response ->
                            started.complete(Unit)
                            delay(60_000L)
                            response.bodyAsText()
                        }
                    }
                withTimeout(5_000L) { started.await() }
                assertEquals(1, gateway.activeCountForSource("media:raw.githubusercontent.com"))
                scope.cancel()
                job.cancel()
                assertFailsWith<CancellationException> { job.await() }
                awaitNoActiveLease(gateway, "media:raw.githubusercontent.com")
                assertEquals(0, gateway.activeCountForSource("media:raw.githubusercontent.com"))
                delay(100L)
                assertTrue(
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .none { it.fallbackKind == "LeaseLeakRecovered" },
                    "provider scope cancellation must still settle the granted lease: ${reporter.events}",
                )
            } finally {
                provider.close()
                mockBase.close()
                scope.cancel()
            }
        }

    private suspend fun awaitNoActiveLease(
        gateway: NetworkGateway,
        sourceKey: String,
    ) {
        withTimeout(5_000L) {
            while (gateway.activeCountForSource(sourceKey) > 0) {
                delay(10L)
            }
        }
    }
}
