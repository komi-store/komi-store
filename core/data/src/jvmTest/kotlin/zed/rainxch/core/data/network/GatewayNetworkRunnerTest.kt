package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.mirror.MirrorLatencyProbeImpl
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorStatus
import zed.rainxch.core.domain.model.mirror.MirrorType
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.UserRetry
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Suppress("LongMethod")
class GatewayNetworkRunnerTest {
    @Serializable
    private data class SamplePayload(
        val name: String,
    )

    private class RecordingGateway(
        private val onAdmit: suspend (NetworkEgress, NetworkAttemptContext) -> NetworkGateway.Admission,
    ) : NetworkGateway {
        override val config = NetworkGatewayConfig()
        override val availabilitySignals = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        override val statusFlow = MutableStateFlow(GatewayUiStatus())
        override val networkGeneration = 0L

        val admitted = CopyOnWriteArrayList<Pair<NetworkEgress, NetworkAttemptContext>>()
        val signals = CopyOnWriteArrayList<Pair<NetworkEgress, AdapterSignal>>()
        val releasedCount = AtomicInteger(0)
        private val nextLeaseId = AtomicLong(1L)

        fun grantLease(): NetworkGateway.Admission.Grant =
            NetworkGateway.Admission.Grant(NetworkGateway.Lease(nextLeaseId.getAndIncrement()))

        override suspend fun admit(
            egress: NetworkEgress,
            context: NetworkAttemptContext,
        ): NetworkGateway.Admission {
            admitted += egress to context
            return onAdmit(egress, context)
        }

        override suspend fun release(lease: NetworkGateway.Lease) {
            releasedCount.incrementAndGet()
        }

        override suspend fun reportSignal(
            egress: NetworkEgress,
            signal: AdapterSignal,
            context: NetworkAttemptContext?,
        ) {
            signals += egress to signal
        }

        override suspend fun acquireAuthFreeze(
            scope: AuthFreezeLease.Scope,
            timeoutMs: Long,
        ): AuthFreezeLease = throw UnsupportedOperationException()

        override suspend fun onNetworkGenerationChanged() = Unit

        override suspend fun resetSoftState() = Unit

        override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = false
    }

    @Test
    fun interactiveAndBatchPoolsRouteCorrectlyAndReleaseLeaseWithSignal() =
        runBlocking {
            lateinit var gateway: RecordingGateway
            gateway = RecordingGateway { _, _ -> gateway.grantLease() }
            val runner = GatewayNetworkRunner(gateway)

            val mockClient =
                HttpClient(
                    MockEngine {
                        respond("ok", HttpStatusCode.OK)
                    },
                )
            try {
                val interactiveValue =
                    runner.runHttpResponse(
                        egress =
                            NetworkEgress(
                                host = "api.github.com",
                                credentialGroup = "github-core:user",
                                source = NetworkSource.Browse,
                                trafficClass = NetworkTrafficClass.InteractiveUi,
                            ),
                        context =
                            NetworkAttemptContext(
                                owner = "HomeRepo",
                                operationId = "trending",
                                demand = TaskDemand.ForegroundNeeded,
                                userInitiated = true,
                            ),
                        request = { mockClient.get("https://api.github.com/search/repositories") },
                        decode = { it.status.value },
                    )
                assertEquals(200, interactiveValue)

                val batchResult =
                    runner.runGithubResult(
                        owner = "DevProfile",
                        operationId = "verify-batch",
                        source = NetworkSource.Prefetch,
                        trafficClass = NetworkTrafficClass.BatchScan,
                        demand = TaskDemand.SpareCapacityOnly,
                        isSignedInOverride = true,
                    ) {
                        Result.success("batch-ok")
                    }
                assertEquals("batch-ok", batchResult.getOrThrow())

                assertEquals(2, gateway.admitted.size)
                assertEquals(NetworkTrafficClass.InteractiveUi, gateway.admitted[0].first.trafficClass)
                assertTrue(gateway.admitted[0].second.userInitiated)
                assertEquals(NetworkTrafficClass.BatchScan, gateway.admitted[1].first.trafficClass)
                assertEquals(TaskDemand.SpareCapacityOnly, gateway.admitted[1].second.demand)
                assertEquals(2, gateway.releasedCount.get())
                assertEquals(2, gateway.signals.size)
                assertEquals(AdapterSignal.Ok, gateway.signals[0].second)
                assertEquals(AdapterSignal.Ok, gateway.signals[1].second)
            } finally {
                mockClient.close()
            }
        }

    @Test
    fun failFastAuthRequiredThrowsStructuredGatewayAccessDeniedException() =
        runBlocking {
            val gateway =
                RecordingGateway { _, _ ->
                    NetworkGateway.Admission.FailFast(
                        code = FailureCode.AuthRequired,
                        reason = "anonDirectRestricted",
                    )
                }
            val runner = GatewayNetworkRunner(gateway)

            val thrown =
                assertFailsWith<GatewayAccessDeniedException> {
                    runner.runGithubResult<String>(
                        owner = "SearchRepo",
                        operationId = "search",
                        source = NetworkSource.Search,
                        trafficClass = NetworkTrafficClass.InteractiveUi,
                        isSignedInOverride = false,
                    ) {
                        Result.success("unreachable")
                    }
                }
            assertEquals(GatewayAccessNotice.AuthRequired, thrown.notice)
            assertEquals(0, gateway.releasedCount.get())
        }

    @Test
    fun failFastCooldownActiveCarriesRemainingMsAndTheHost() =
        runBlocking {
            val gateway =
                RecordingGateway { _, _ ->
                    NetworkGateway.Admission.FailFast(
                        code = FailureCode.CooldownActive,
                        retryAfterMs = 12_500L,
                        reason = "rateLimitCooldown",
                    )
                }
            val runner = GatewayNetworkRunner(gateway)

            val result =
                runner.runBackendResult<String>(
                    owner = "HomeRepo",
                    operationId = "trending",
                    source = NetworkSource.Browse,
                ) {
                    Result.success("unreachable")
                }
            val thrown = assertIs<GatewayAccessDeniedException>(result.exceptionOrNull())
            val notice = assertIs<GatewayAccessNotice.CooldownActive>(thrown.notice)
            assertEquals(12_500L, notice.remainingMs)
            assertEquals(GatewayNetworkRunner.BACKEND_HOST, notice.host)
        }

    @Test
    fun cancellationReleasesLeaseReportsCleanCancelledAndRethrows() =
        runBlocking {
            lateinit var gateway: RecordingGateway
            gateway = RecordingGateway { _, _ -> gateway.grantLease() }
            val runner = GatewayNetworkRunner(gateway)

            val entered = CompletableDeferred<Unit>()
            val job =
                async {
                    runner.execute(
                        egress =
                            NetworkEgress(
                                host = "api.github.com",
                                credentialGroup = "github-core:user",
                                source = NetworkSource.Details,
                                trafficClass = NetworkTrafficClass.InteractiveUi,
                            ),
                        context =
                            NetworkAttemptContext(
                                owner = "DetailsRepo",
                                operationId = "fetch-repo",
                                demand = TaskDemand.ForegroundNeeded,
                            ),
                    ) {
                        entered.complete(Unit)
                        delay(60_000L)
                        "never"
                    }
                }

            withTimeout(5_000L) { entered.await() }
            job.cancel()

            assertFailsWith<CancellationException> { job.await() }
            assertEquals(1, gateway.releasedCount.get())
            assertEquals(1, gateway.signals.size)
            val terminal = assertIs<AdapterSignal.TargetTerminal>(gateway.signals[0].second)
            assertEquals(AdapterSignal.TerminalKind.CleanCancelled, terminal.kind)
        }

    @Test
    fun runBackendResultWithNextHopClassifies404AsSoftGlitchAndWithoutNextHopAsTargetNotFound() =
        runBlocking {
            lateinit var gateway: RecordingGateway
            gateway = RecordingGateway { _, _ -> gateway.grantLease() }
            val runner = GatewayNetworkRunner(gateway, tokenStore = FakeTokenStore("gho_signed"))

            val fallbackable =
                runner.runBackendResult<String>(
                    owner = "DetailsRepo",
                    operationId = "backend-private-404",
                    source = NetworkSource.Details,
                    hasNextHop = true,
                ) {
                    Result.failure(BackendException(404, "not found in backend"))
                }
            assertTrue(fallbackable.isFailure)

            val terminal404 =
                runner.runBackendResult<String>(
                    owner = "DetailsRepo",
                    operationId = "backend-no-hop-404",
                    source = NetworkSource.Details,
                    hasNextHop = false,
                ) {
                    Result.failure(BackendException(404, "not found"))
                }
            assertTrue(terminal404.isFailure)

            val anonRunner = GatewayNetworkRunner(gateway)
            val anon404 =
                anonRunner.runBackendResult<String>(
                    owner = "DetailsRepo",
                    operationId = "backend-anon-404",
                    source = NetworkSource.Details,
                    hasNextHop = true,
                ) {
                    Result.failure(BackendException(404, "not found"))
                }
            assertTrue(anon404.isFailure)

            assertEquals(3, gateway.signals.size)
            val first = assertIs<AdapterSignal.SoftGlitch>(gateway.signals[0].second)
            assertEquals("hopMissFallbackable", first.reason)
            val second = assertIs<AdapterSignal.TargetTerminal>(gateway.signals[1].second)
            assertEquals(AdapterSignal.TerminalKind.TargetNotFound, second.kind)
            val third = assertIs<AdapterSignal.TargetTerminal>(gateway.signals[2].second)
            assertEquals(AdapterSignal.TerminalKind.TargetNotFound, third.kind)
        }

    @Test
    fun runHostHttpFake200HtmlPayloadReportsHardFailInvalidPayload() =
        runBlocking {
            lateinit var gateway: RecordingGateway
            gateway = RecordingGateway { _, _ -> gateway.grantLease() }
            val runner = GatewayNetworkRunner(gateway)
            val json = Json { ignoreUnknownKeys = true }
            val mockClient =
                HttpClient(
                    MockEngine {
                        respond(
                            content = "<html><body>Captive Portal</body></html>",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString()),
                        )
                    },
                )
            try {
                assertFailsWith<Exception> {
                    runner.runHostHttp(
                        host = "raw.githubusercontent.com",
                        credentialGroup = "offline",
                        sourceKey = "offline:raw.githubusercontent.com",
                        owner = "FeedRepo",
                        operationId = "feed-offline",
                        source = NetworkSource.Browse,
                        request = { mockClient.get("https://raw.githubusercontent.com/demo/feed.json") },
                        decode = { response -> json.decodeFromString<SamplePayload>(response.bodyAsText()) },
                    )
                }
                assertEquals(1, gateway.releasedCount.get())
                assertEquals(1, gateway.signals.size)
                val hardFail = assertIs<AdapterSignal.HardFail>(gateway.signals[0].second)
                assertEquals("invalidPayload", hardFail.reason)
                assertFalse(hardFail.isConnectivityError)
            } finally {
                mockClient.close()
            }
        }

    @Test
    fun mirrorLatencyProbeReportsHardFailRateLimitedAndOkAccurately() =
        runBlocking {
            lateinit var gateway: RecordingGateway
            gateway = RecordingGateway { _, _ -> gateway.grantLease() }
            val mockClient =
                HttpClient(
                    MockEngine { request ->
                        when (request.url.host) {
                            "ok.mirror.invalid" -> {
                                respond("ok", HttpStatusCode.OK)
                            }

                            "dead500.mirror.invalid" -> {
                                respond("down", HttpStatusCode.InternalServerError)
                            }

                            "rl429.mirror.invalid" -> {
                                respond(
                                    content = "limited",
                                    status = HttpStatusCode.TooManyRequests,
                                    headers = headersOf(HttpHeaders.RetryAfter, "30"),
                                )
                            }

                            "timeout.mirror.invalid" -> {
                                throw IOException("connect timed out")
                            }

                            else -> {
                                respond("missing", HttpStatusCode.NotFound)
                            }
                        }
                    },
                )
            try {
                val probe = MirrorLatencyProbeImpl(client = mockClient, gateway = gateway)
                val mirrors =
                    listOf(
                        MirrorConfig("ok", "Ok", "https://ok.mirror.invalid/{url}", MirrorType.COMMUNITY, MirrorStatus.UNKNOWN, null, null),
                        MirrorConfig(
                            "dead",
                            "Dead",
                            "https://dead500.mirror.invalid/{url}",
                            MirrorType.COMMUNITY,
                            MirrorStatus.UNKNOWN,
                            null,
                            null,
                        ),
                        MirrorConfig(
                            "rl",
                            "RateLimited",
                            "https://rl429.mirror.invalid/{url}",
                            MirrorType.COMMUNITY,
                            MirrorStatus.UNKNOWN,
                            null,
                            null,
                        ),
                        MirrorConfig(
                            "timeout",
                            "Timeout",
                            "https://timeout.mirror.invalid/{url}",
                            MirrorType.COMMUNITY,
                            MirrorStatus.UNKNOWN,
                            null,
                            null,
                        ),
                    )
                val results = probe.probe(mirrors)

                assertEquals(setOf("ok"), results.keys)
                val byHost = gateway.signals.groupBy({ it.first.host }, { it.second })

                assertTrue(byHost["ok.mirror.invalid"].orEmpty().all { it == AdapterSignal.Ok })
                val deadSignals = byHost["dead500.mirror.invalid"].orEmpty()
                assertTrue(deadSignals.isNotEmpty())
                assertTrue(deadSignals.all { it is AdapterSignal.HardFail })
                val rlSignals = byHost["rl429.mirror.invalid"].orEmpty()
                assertTrue(rlSignals.isNotEmpty())
                assertTrue(rlSignals.all { it is AdapterSignal.RateLimited })
                val timeoutSignals = byHost["timeout.mirror.invalid"].orEmpty()
                assertTrue(timeoutSignals.isNotEmpty())
                assertTrue(timeoutSignals.all { it is AdapterSignal.HardFail && it.isConnectivityError })
            } finally {
                mockClient.close()
            }
        }

    @Test
    fun mirrorLatencyProbeUsesSharedHostExtractionAndQueuedCancellationReportsNothing() =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val admitGate = CompletableDeferred<Unit>()
            lateinit var gateway: RecordingGateway
            gateway =
                RecordingGateway { _, _ ->
                    entered.complete(Unit)
                    admitGate.await()
                    gateway.grantLease()
                }
            val mockClient =
                HttpClient(
                    MockEngine { request ->
                        respond("ok:${request.url.host}", HttpStatusCode.OK)
                    },
                )
            try {
                val probe = MirrorLatencyProbeImpl(client = mockClient, gateway = gateway)
                val mirror =
                    MirrorConfig(
                        "port-mirror",
                        "Port Mirror",
                        "https://port-mirror.invalid:8443/{url}",
                        MirrorType.COMMUNITY,
                        MirrorStatus.UNKNOWN,
                        null,
                        null,
                    )
                val job = async { probe.probe(listOf(mirror)) }
                withTimeout(5_000L) { entered.await() }
                job.cancel()
                assertFailsWith<CancellationException> { job.await() }
                assertTrue(gateway.signals.isEmpty(), "queued cancellation must not report a probe signal")

                admitGate.complete(Unit)
                val results = withTimeout(5_000L) { probe.probe(listOf(mirror)) }
                assertEquals(setOf("port-mirror"), results.keys)
                assertTrue(gateway.admitted.any { it.first.host == "port-mirror.invalid" })
                assertTrue(gateway.admitted.none { it.first.host.contains(':') })
            } finally {
                admitGate.complete(Unit)
                mockClient.close()
            }
        }

    @Test
    fun runHttpResponseDecodeMayReturnEarlyWithoutConsumingTheBody() =
        runBlocking {
            lateinit var gateway: RecordingGateway
            gateway = RecordingGateway { _, _ -> gateway.grantLease() }
            val runner = GatewayNetworkRunner(gateway)
            val mockClient =
                HttpClient(
                    MockEngine {
                        respond("payload", HttpStatusCode.OK)
                    },
                )
            try {
                val value =
                    runner.runHttpResponse(
                        egress =
                            NetworkEgress(
                                host = "api.github.com",
                                credentialGroup = "github-core:user",
                                source = NetworkSource.Browse,
                                trafficClass = NetworkTrafficClass.InteractiveUi,
                            ),
                        context =
                            NetworkAttemptContext(
                                owner = "HomeRepo",
                                operationId = "early-return",
                            ),
                        request = { mockClient.get("https://api.github.com/repos/a/b") },
                        decode = { 42 },
                    )
                assertEquals(42, value)
                assertEquals(1, gateway.releasedCount.get())
                assertEquals(1, gateway.signals.size)
                assertEquals(AdapterSignal.Ok, gateway.signals.single().second)
            } finally {
                mockClient.close()
            }
        }

    @Test
    fun queuedCancellationDoesNotReportCleanCancelled() =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val admitGate = CompletableDeferred<Unit>()
            lateinit var gateway: RecordingGateway
            gateway =
                RecordingGateway { _, _ ->
                    entered.complete(Unit)
                    admitGate.await()
                    gateway.grantLease()
                }
            val runner = GatewayNetworkRunner(gateway)
            val job =
                launch {
                    runner.execute(
                        egress =
                            NetworkEgress(
                                host = "queued.example",
                                credentialGroup = "g:queued",
                                trafficClass = NetworkTrafficClass.InteractiveUi,
                                source = NetworkSource.Browse,
                            ),
                        context = NetworkAttemptContext(operationId = "queued-op", owner = "tests"),
                    ) {}
                    return@launch
                }
            withTimeout(5_000L) { entered.await() }
            job.cancel()
            job.join()
            assertTrue(gateway.signals.isEmpty(), "waiting-stage cancellation must not report a host signal")
            assertEquals(0, gateway.releasedCount.get())
            admitGate.complete(Unit)
            Unit
        }

    @Test
    fun preGrantExceptionDoesNotReportHostSignalAndForgejoCatchesSwitchHop() =
        runBlocking {
            val failingGateway =
                RecordingGateway { _, _ ->
                    throw IllegalStateException("admit exploded before grant")
                }
            val runner = GatewayNetworkRunner(failingGateway)
            assertFailsWith<IllegalStateException> {
                runner.execute(
                    egress =
                        NetworkEgress(
                            host = "pregrant.example",
                            credentialGroup = "g:pregrant",
                            trafficClass = NetworkTrafficClass.InteractiveUi,
                            source = NetworkSource.Browse,
                        ),
                    context = NetworkAttemptContext(operationId = "pregrant-op", owner = "tests"),
                ) { "never" }
            }
            assertTrue(failingGateway.signals.isEmpty(), "exceptions before lease grant must not report host signals")

            val switchGateway =
                RecordingGateway { _, _ ->
                    NetworkGateway.Admission.SwitchHop(FailureCode.NetworkUnreachable, reason = "channelSuspended")
                }
            val switchRunner = GatewayNetworkRunner(switchGateway)
            val forgejoResult =
                switchRunner.runForgejoResult<String>(
                    host = "codeberg.org",
                    owner = "DetailsRepo",
                    operationId = "forgejo-switch",
                    source = NetworkSource.Details,
                ) { Result.success("never") }
            assertIs<GatewaySwitchHopException>(forgejoResult.exceptionOrNull())
            Unit
        }

    @Test
    fun aRetryTapMarksTheRequestsItStarts() =
        runBlocking {
            lateinit var gateway: RecordingGateway
            gateway = RecordingGateway { _, _ -> gateway.grantLease() }
            val runner = GatewayNetworkRunner(gateway)
            val scene = RequestResidency.SceneBound(SceneTicket(SceneSlot.StackScreen, "retry"))

            suspend fun load(): String =
                runner.runGithub(
                    owner = "HomeRepo",
                    operationId = "trending",
                    source = NetworkSource.Browse,
                ) { "ok" }

            withContext(RequestResidencyElement(scene)) { load() }
            withContext(RequestResidencyElement(scene) + UserRetry) { load() }
            withContext(UserRetry) {
                runner.execute(
                    egress =
                        NetworkEgress(
                            host = "codeberg.org",
                            credentialGroup = "forgejo:codeberg.org:anon",
                            trafficClass = NetworkTrafficClass.InteractiveUi,
                            source = NetworkSource.Browse,
                        ),
                    context = NetworkAttemptContext(operationId = "bound", owner = "tests", residency = scene),
                ) { "ok" }
            }

            val contexts = gateway.admitted.map { it.second }
            assertEquals(listOf(false, true, true), contexts.map { it.effectiveUserTappedRetry() })
            assertTrue(contexts.all { it.residency == scene })
        }
}
