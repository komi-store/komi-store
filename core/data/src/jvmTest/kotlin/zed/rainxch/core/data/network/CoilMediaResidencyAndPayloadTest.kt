package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.scheduling.CredentialGenerationTracker
import zed.rainxch.core.data.scheduling.DefaultEgressCooldownSource
import zed.rainxch.core.data.scheduling.DefaultNetworkGateway
import zed.rainxch.core.data.scheduling.DefaultSceneRegistry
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
import zed.rainxch.core.data.scheduling.RecordingDiagnosticReporter
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.network.ALLOW_OVERSIZE_IMAGE_HEADER
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.SCENE_TICKET_HEADER
import zed.rainxch.core.domain.scheduling.SceneRegistry
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Suppress("LongMethod")
class CoilMediaResidencyAndPayloadTest {
    @Test
    fun sceneTicketHeaderIsStrippedFromWireAndSurvives302Redirect() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val clock = FakeMonotonicClock(1_000L)
            val registry = DefaultSceneRegistry(nowMonotonicMs = { clock.nowMs() })
            val ticket = SceneTicket(SceneSlot.DetailPane, "main:openclaw")
            registry.enterVisible(ticket)
            val reporter = RecordingDiagnosticReporter()
            val gateway = createGatewayWithRegistry(scope, clock, registry, reporter)
            val wireHeaders = CopyOnWriteArrayList<String?>()
            val mockBase =
                HttpClient(
                    MockEngine { request ->
                        wireHeaders += request.headers[SCENE_TICKET_HEADER]
                        if (request.url.encodedPath.endsWith("/redirect")) {
                            respond(
                                content = "",
                                status = HttpStatusCode.Found,
                                headers = headersOf(HttpHeaders.Location, "https://avatars.githubusercontent.com/u/99"),
                            )
                        } else {
                            respond("avatar-ok", HttpStatusCode.OK)
                        }
                    },
                ) {
                    install(HttpRedirect) { checkHttpMethod = false }
                }
            val provider = CoilHttpClientProvider.createForTesting(mockBase, gateway, scope)
            try {
                val body =
                    provider.client
                        .prepareGet("https://github.com/openclaw/redirect") {
                            header(SCENE_TICKET_HEADER, ticket.toHeaderValue())
                        }.execute { it.bodyAsText() }
                assertEquals("avatar-ok", body)
                assertEquals(2, wireHeaders.size)
                assertTrue(wireHeaders.all { it == null }, "Internal scene ticket header must never leak on wire: $wireHeaders")
                assertTrue(
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .none { it.fallbackKind == "UnboundUiRequestDetected" },
                    "Both redirect hops must preserve SceneBound residency without UnboundUiRequestDetected: ${reporter.events}",
                )
            } finally {
                provider.close()
                mockBase.close()
                scope.cancel()
            }
        }

    @Test
    fun oversizeContentLengthAndChunkedStreamAbortWithAdapterSignalOk() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val clock = FakeMonotonicClock(1_000L)
            val reporter = RecordingDiagnosticReporter()
            val gateway = createGatewayWithRegistry(scope, clock, null, reporter)
            val oversizeChunkedBytes = ByteArray((CoilHttpClientProvider.MAX_IMAGE_BYTES + 32_768L).toInt()) { 7 }
            val mockBase =
                HttpClient(
                    MockEngine { request ->
                        if (request.url.encodedPath.endsWith("/header-huge.png")) {
                            respond(
                                content = "",
                                status = HttpStatusCode.OK,
                                headers =
                                    headersOf(
                                        HttpHeaders.ContentLength,
                                        (CoilHttpClientProvider.MAX_IMAGE_BYTES + 1L).toString(),
                                    ),
                            )
                        } else {
                            respond(
                                content = ByteReadChannel(oversizeChunkedBytes),
                                status = HttpStatusCode.OK,
                            )
                        }
                    },
                )
            val provider = CoilHttpClientProvider.createForTesting(mockBase, gateway, scope)
            try {
                assertFailsWith<MediaPayloadTooLargeException> {
                    provider.client.prepareGet("https://avatars.githubusercontent.com/header-huge.png").execute { it.bodyAsText() }
                }
                val streamError =
                    assertFailsWith<IOException> {
                        provider.client.prepareGet("https://avatars.githubusercontent.com/chunked-huge.png").execute { response ->
                            response.bodyAsChannel().readBuffer()
                        }
                    }
                val oversizeCause =
                    generateSequence<Throwable>(streamError) { it.cause }
                        .filterIsInstance<MediaPayloadTooLargeException>()
                        .firstOrNull()
                assertTrue(
                    oversizeCause != null && oversizeCause.bytesObserved > CoilHttpClientProvider.MAX_IMAGE_BYTES,
                    "Chunked stream abort must carry MediaPayloadTooLargeException in cause chain, got: $streamError",
                )
                awaitNoActiveLease(gateway, "media:avatars.githubusercontent.com")
                assertEquals(0, gateway.channelSnapshot("avatars.githubusercontent.com").hardFailures)
                val fallbacks = reporter.events.filterIsInstance<SchedulingFallbackEvent>()
                assertTrue(
                    fallbacks.none { it.fallbackKind == "StopTimedOut" || it.fallbackKind == "LeaseLeakRecovered" },
                    "Oversize abort must settle cleanly as Ok without zombie/leak: $fallbacks",
                )
            } finally {
                provider.close()
                mockBase.close()
                scope.cancel()
            }
        }

    @Test
    fun allowOversizeHeaderIsStrippedFromWireAndSurvivesRedirectUpToApprovedLimit() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val clock = FakeMonotonicClock(1_000L)
            val reporter = RecordingDiagnosticReporter()
            val gateway = createGatewayWithRegistry(scope, clock, null, reporter)
            val wireHeaders = CopyOnWriteArrayList<String?>()
            val sixMegabytes = ByteArray((CoilHttpClientProvider.MAX_IMAGE_BYTES + 1024L * 1024L).toInt()) { 3 }
            val mockBase =
                HttpClient(
                    MockEngine { request ->
                        wireHeaders += request.headers[ALLOW_OVERSIZE_IMAGE_HEADER]
                        when {
                            request.url.encodedPath.endsWith("/redirect-large") -> {
                                respond(
                                    content = "",
                                    status = HttpStatusCode.Found,
                                    headers = headersOf(HttpHeaders.Location, "https://raw.githubusercontent.com/final-6mb.png"),
                                )
                            }

                            request.url.encodedPath.endsWith("/final-6mb.png") -> {
                                respond(
                                    content = ByteReadChannel(sixMegabytes),
                                    status = HttpStatusCode.OK,
                                )
                            }

                            request.url.encodedPath.endsWith("/too-huge-51mb.png") -> {
                                respond(
                                    content = "",
                                    status = HttpStatusCode.OK,
                                    headers =
                                        headersOf(
                                            HttpHeaders.ContentLength,
                                            (CoilHttpClientProvider.MAX_APPROVED_IMAGE_BYTES + 1L).toString(),
                                        ),
                                )
                            }

                            else -> {
                                respond("", HttpStatusCode.NotFound)
                            }
                        }
                    },
                ) {
                    install(HttpRedirect) { checkHttpMethod = false }
                }
            val provider = CoilHttpClientProvider.createForTesting(mockBase, gateway, scope)
            try {
                val readSize =
                    provider.client
                        .prepareGet("https://github.com/acme/redirect-large") {
                            header(ALLOW_OVERSIZE_IMAGE_HEADER, "1")
                        }.execute { response ->
                            response.bodyAsChannel().readBuffer().size
                        }
                assertEquals(sixMegabytes.size.toLong(), readSize)
                assertEquals(2, wireHeaders.size)
                assertTrue(
                    wireHeaders.all { it == null },
                    "ALLOW_OVERSIZE_IMAGE_HEADER must never leak onto the wire: $wireHeaders",
                )

                assertFailsWith<MediaPayloadTooLargeException> {
                    provider.client
                        .prepareGet("https://raw.githubusercontent.com/too-huge-51mb.png") {
                            header(ALLOW_OVERSIZE_IMAGE_HEADER, "1")
                        }.execute { it.bodyAsText() }
                }
                awaitNoActiveLease(gateway, "media:raw.githubusercontent.com")
            } finally {
                provider.close()
                mockBase.close()
                scope.cancel()
            }
        }

    @Test
    fun nullableProxyFlowRebuildsOnInitialLoadAndOnReturnToStartupConfig() {
        val dispatcher =
            object : CoroutineDispatcher() {
                private val queue = ArrayDeque<Runnable>()

                override fun dispatch(
                    context: CoroutineContext,
                    block: Runnable,
                ) {
                    queue.addLast(block)
                }

                fun runAll() {
                    while (queue.isNotEmpty()) queue.removeFirst().run()
                }
            }
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val clock = FakeMonotonicClock(1_000L)
        val gateway = createGatewayWithRegistry(scope, clock, null, RecordingDiagnosticReporter())
        val proxyFlow = MutableStateFlow<ProxyConfig?>(null)
        val provider = CoilHttpClientProvider(proxyFlow, gateway, scope)
        val initialClient = provider.client
        try {
            dispatcher.runAll()
            assertTrue(provider.client === initialClient)

            proxyFlow.value = ProxyConfig.None
            dispatcher.runAll()
            val afterLoad = provider.client
            assertTrue(afterLoad !== initialClient)

            proxyFlow.value = ProxyConfig.Http(host = "127.0.0.1", port = 8080)
            dispatcher.runAll()
            val afterHttp = provider.client
            assertTrue(afterHttp !== afterLoad)

            proxyFlow.value = ProxyConfig.None
            dispatcher.runAll()
            assertTrue(provider.client !== afterHttp)
        } finally {
            provider.close()
            scope.cancel()
        }
    }

    @Test
    fun nonStaticMediaFullDataPoolNeverBlocksStaticCdnMuxAndSharedHostFlipStaysBalanced() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val clock = FakeMonotonicClock(1_000L)
            val gateway =
                createGatewayWithRegistry(
                    scope = scope,
                    clock = clock,
                    registry = null,
                    reporter = RecordingDiagnosticReporter(),
                    config = NetworkGatewayConfig(globalMaxConcurrent = 4, hostMaxConcurrent = 4, mediaHostMaxConcurrent = 16),
                )
            try {
                val heldData =
                    (1..4).map { idx ->
                        val egress =
                            NetworkEgress(
                                host = "api$idx.example.com",
                                credentialGroup = "g:$idx",
                                source = NetworkSource.Details,
                                trafficClass = NetworkTrafficClass.InteractiveUi,
                                sourceKey = "src:$idx",
                            )
                        assertIs<NetworkGateway.Admission.Grant>(
                            gateway.admit(egress, NetworkAttemptContext("ui-$idx", "Details", demand = TaskDemand.ForegroundNeeded)),
                        ).lease
                    }
                val shieldsBlocked = CompletableDeferred<Unit>()
                val shieldsRunning = CompletableDeferred<Unit>()
                val shieldsGate = CompletableDeferred<Unit>()
                val shieldsJob =
                    async {
                        gateway.withLease(
                            egress =
                                NetworkEgress(
                                    host = "img.shields.io",
                                    credentialGroup = "media:img.shields.io",
                                    source = NetworkSource.Browse,
                                    trafficClass = NetworkTrafficClass.MediaProbe,
                                    sourceKey = "media:img.shields.io",
                                ),
                            context = NetworkAttemptContext("badge-head", "CoilMedia", residency = RequestResidency.BackgroundResident),
                            onWait = { shieldsBlocked.complete(Unit) },
                        ) {
                            shieldsRunning.complete(Unit)
                            shieldsGate.await()
                            "badge"
                        }
                    }
                withTimeout(2_000L) { shieldsBlocked.await() }
                val staticRawGrant =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(
                            egress =
                                NetworkEgress(
                                    host = "raw.githubusercontent.com",
                                    credentialGroup = "media:raw.githubusercontent.com",
                                    source = NetworkSource.Browse,
                                    trafficClass = NetworkTrafficClass.MediaProbe,
                                    sourceKey = "media:raw.githubusercontent.com",
                                ),
                            context = NetworkAttemptContext("raw-img", "CoilMedia", residency = RequestResidency.BackgroundResident),
                        ),
                    ).lease
                assertEquals(1, gateway.ledger.activeStaticMediaTotal)
                assertEquals(4, gateway.ledger.activeDataTotal)
                gateway.release(heldData[0])
                withTimeout(2_000L) { shieldsRunning.await() }
                gateway.release(heldData[1])
                val rawApiGrant =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(
                            egress =
                                NetworkEgress(
                                    host = "raw.githubusercontent.com",
                                    credentialGroup = "raw:github",
                                    source = NetworkSource.Details,
                                    trafficClass = NetworkTrafficClass.InteractiveUi,
                                    sourceKey = "raw:github",
                                ),
                            context = NetworkAttemptContext("raw-api", "Details", demand = TaskDemand.ForegroundNeeded),
                        ),
                    ).lease
                gateway.release(staticRawGrant)
                assertEquals(0, gateway.ledger.activeStaticMediaTotal)
                assertEquals(4, gateway.ledger.activeDataTotal)
                shieldsGate.complete(Unit)
                gateway.release(rawApiGrant)
                heldData.drop(2).forEach { gateway.release(it) }
                assertIs<NetworkGateway.LeaseOutcome.Executed<String>>(withTimeout(2_000L) { shieldsJob.await() })
                assertEquals(0, gateway.ledger.activeDataTotal)
                assertEquals(0, gateway.ledger.activeStaticMediaTotal)
            } finally {
                scope.cancel()
            }
        }

    private fun createGatewayWithRegistry(
        scope: CoroutineScope,
        clock: FakeMonotonicClock,
        registry: SceneRegistry?,
        reporter: RecordingDiagnosticReporter,
        config: NetworkGatewayConfig = NetworkGatewayConfig(requestsPerWindow = 500),
    ): DefaultNetworkGateway {
        val credentials = CredentialGenerationTracker(FakeTokenStore("tok"), FakeHostTokenRepository())
        return DefaultNetworkGateway(
            cooldownSource = DefaultEgressCooldownSource(FakeRateLimitRepository(), credentials, clock),
            monotonicClock = clock,
            reporter = reporter,
            scope = scope,
            initialConfig = config,
            sceneRegistry = registry,
        )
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
