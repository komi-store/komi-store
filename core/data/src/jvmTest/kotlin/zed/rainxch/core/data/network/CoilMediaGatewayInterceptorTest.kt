package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.scheduling.NetworkAdmissionOutcome
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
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
        config: NetworkGatewayConfig =
            NetworkGatewayConfig(
                globalMaxConcurrent = 6,
                requestsPerWindow = requestsPerWindow,
                poolBudgets =
                    mapOf(
                        DataPoolKind.InteractiveUi to PoolBudget(minGuaranteed = 2, maxTotal = 2),
                        DataPoolKind.MediaProbe to PoolBudget(minGuaranteed = 2, maxTotal = 2),
                    ),
            ),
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
            initialConfig = config,
        )
    }

    @Test
    fun redirect_responses_are_not_negatively_cached_or_reported_as_soft_glitch() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val gateway = createGateway(scope)
            val signals = CopyOnWriteArrayList<Pair<String, AdapterSignal>>()
            val recordingGateway =
                object : NetworkGateway by gateway {
                    override suspend fun reportSignal(
                        egress: NetworkEgress,
                        signal: AdapterSignal,
                        context: NetworkAttemptContext?,
                    ) {
                        signals += egress.host to signal
                        gateway.reportSignal(egress, signal, context)
                    }
                }
            val redirectUrl = "https://raw.githubusercontent.com/demo/redirect.png"
            val finalUrl = "https://raw.githubusercontent.com/demo/final.png"
            var engineCalls = 0
            val mockBase =
                HttpClient(
                    MockEngine { request ->
                        engineCalls += 1
                        when (request.url.toString()) {
                            redirectUrl -> {
                                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, finalUrl))
                            }

                            finalUrl -> {
                                respond("image-bytes", HttpStatusCode.OK)
                            }

                            else -> {
                                respond("unexpected", HttpStatusCode.NotFound)
                            }
                        }
                    },
                )
            val provider = CoilHttpClientProvider.createForTesting(mockBase, recordingGateway, scope)
            try {
                repeat(2) { index ->
                    val result =
                        withTimeout(5_000L) {
                            provider.client.prepareGet(redirectUrl).execute { response ->
                                response.status.value to response.bodyAsText()
                            }
                        }
                    assertEquals(200 to "image-bytes", result, "redirect attempt ${index + 1}")
                }
                assertEquals(4, engineCalls, "neither hop of a redirect may poison the negative cache")
                awaitNoActiveLease(gateway, "media:raw.githubusercontent.com")
                withTimeout(2_000L) {
                    while (signals.size < 2) delay(10L)
                }
                assertTrue(
                    signals.none { it.second is AdapterSignal.SoftGlitch },
                    "intermediate redirect responses must not report SoftGlitch: $signals",
                )
                assertTrue(
                    signals.all { it.second == AdapterSignal.Ok },
                    "only the final 200 response may settle a signal: $signals",
                )
            } finally {
                provider.close()
                mockBase.close()
                scope.cancel()
            }
        }

    @Test
    fun proxy_config_change_before_collector_starts_rebuilds_from_the_initial_config() {
        val dispatcher = QueuedDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val gateway = createGateway(scope)
        val proxyConfigFlow = MutableStateFlow<ProxyConfig>(ProxyConfig.None)
        val provider = CoilHttpClientProvider(proxyConfigFlow, gateway, scope)
        val initialClient = provider.client
        try {
            proxyConfigFlow.value = ProxyConfig.Http(host = "127.0.0.1", port = 8080)
            dispatcher.runAll()

            assertTrue(
                provider.client !== initialClient,
                "a first flow frame that differs from the build-time config must rebuild the client",
            )
        } finally {
            provider.close()
            scope.cancel()
        }
    }

    @Test
    fun unchanged_first_flow_frame_does_not_rebuild_the_initial_client() {
        val dispatcher = QueuedDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val gateway = createGateway(scope)
        val proxyConfigFlow = MutableStateFlow<ProxyConfig>(ProxyConfig.None)
        val provider = CoilHttpClientProvider(proxyConfigFlow, gateway, scope)
        val initialClient = provider.client
        try {
            dispatcher.runAll()

            assertTrue(provider.client === initialClient)
        } finally {
            provider.close()
            scope.cancel()
        }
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
    fun transient_media_failure_recovers_immediately_without_negative_cache() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val gateway = createGateway(scope)
            var engineCalls = 0
            val mockBase =
                HttpClient(
                    MockEngine {
                        engineCalls += 1
                        if (engineCalls == 1) {
                            respond("no", HttpStatusCode.InternalServerError)
                        } else {
                            respond("ok-avatar", HttpStatusCode.OK)
                        }
                    },
                )
            val provider = CoilHttpClientProvider.createForTesting(mockBase, gateway, scope)
            try {
                val url = "https://avatars.githubusercontent.com/u/2"
                var firstStatus = 0
                provider.client.prepareGet(url).execute { response ->
                    firstStatus = response.status.value
                    response.bodyAsText()
                }
                assertEquals(500, firstStatus)

                var secondStatus = 0
                var secondBody = ""
                provider.client.prepareGet(url).execute { response ->
                    secondStatus = response.status.value
                    secondBody = response.bodyAsText()
                }
                assertEquals(200, secondStatus)
                assertEquals("ok-avatar", secondBody)
                assertEquals(2, engineCalls)
                awaitNoActiveLease(gateway, "media:avatars.githubusercontent.com")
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
    fun hundred_concurrent_avatar_requests_reach_true_parallelism_with_zero_window_or_timeout_refusals() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val reporter = RecordingDiagnosticReporter()
            val gateway =
                createGateway(
                    scope = scope,
                    reporter = reporter,
                    config = NetworkGatewayConfig(requestsPerWindow = 60),
                )
            val inFlight = AtomicInteger(0)
            val peakInFlight = AtomicInteger(0)
            val mockBase =
                HttpClient(
                    MockEngine { request ->
                        val active = inFlight.incrementAndGet()
                        peakInFlight.accumulateAndGet(active, ::maxOf)
                        try {
                            delay(30L)
                            respond("avatar:${request.url.encodedPath}", HttpStatusCode.OK)
                        } finally {
                            inFlight.decrementAndGet()
                        }
                    },
                )
            val provider = CoilHttpClientProvider.createForTesting(mockBase, gateway, scope)
            try {
                // Simulate rapid viewport scrolling across 100 avatar cards (32 concurrent decoders feeding the gateway).
                val viewportConcurrency = Semaphore(32)
                val results =
                    (0 until 100)
                        .map { index ->
                            async(Dispatchers.Default) {
                                viewportConcurrency.withPermit {
                                    provider.client
                                        .prepareGet("https://avatars.githubusercontent.com/u/$index")
                                        .execute { response ->
                                            response.status.value to response.bodyAsText()
                                        }
                                }
                            }
                        }.awaitAll()

                assertEquals(100, results.size)
                assertTrue(results.all { (status, _) -> status == 200 }, "All 100 avatar requests must succeed")
                assertTrue(
                    peakInFlight.get() >= 4,
                    "Pure CDN media host must achieve >= 4 parallel in-flight requests, got ${peakInFlight.get()}",
                )
                assertTrue(
                    peakInFlight.get() <= NetworkGatewayConfig.DEFAULT_MEDIA_HOST_MAX,
                    "Pure CDN media host must respect mediaHostMaxConcurrent, got ${peakInFlight.get()}",
                )
                val admissions = reporter.events.filterIsInstance<NetworkAdmissionOutcome>()
                assertTrue(
                    admissions.none {
                        it.waitReason?.contains("requestWindow", ignoreCase = true) == true ||
                            it.reasonCode?.contains("requestWindow", ignoreCase = true) == true
                    },
                    "MediaProbe must never hit the 60/60s requestWindow: $admissions",
                )
                assertTrue(
                    admissions.none {
                        it.waitReason?.contains("mediaQueue", ignoreCase = true) == true ||
                            it.reasonCode?.contains("mediaQueue", ignoreCase = true) == true
                    },
                    "100 concurrent avatars must finish cleanly without mediaQueueTimeout/overflow: $admissions",
                )
                val fallbacks = reporter.events.filterIsInstance<SchedulingFallbackEvent>()
                assertTrue(
                    fallbacks.none {
                        it.fallbackKind == "LeaseLeakRecovered" ||
                            it.fallbackKind == "MediaQueueTimeout" ||
                            it.fallbackKind == "MediaQueueDropOldest"
                    },
                    "Zero LeaseLeakRecovered/MediaQueueTimeout/MediaQueueDropOldest allowed during 100-avatar burst: $fallbacks",
                )
                awaitNoActiveLease(gateway, "media:avatars.githubusercontent.com")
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

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val queued = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queued.addLast(block)
        }

        fun runAll() {
            while (queued.isNotEmpty()) {
                queued.removeFirst().run()
            }
        }
    }
}
