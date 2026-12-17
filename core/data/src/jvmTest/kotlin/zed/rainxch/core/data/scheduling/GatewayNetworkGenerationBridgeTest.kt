package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.network.MirrorActive
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.repository.NoopLogger
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.repository.DEFAULT_MAX_CONCURRENT_REQUESTS
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GatewayNetworkGenerationBridgeTest {
    @Test
    fun proxyAndMirrorChangesAdvanceGatewayGeneration() =
        runBlocking {
            val savedConfigs = ProxyScope.entries.associateWith { ProxyManager.configFlow(it).value }
            val savedMirror = ProxyManager.currentMirror()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                ProxyManager.setConfig(ProxyScope.DISCOVERY, ProxyConfig.None)
                ProxyManager.setConfig(ProxyScope.DOWNLOAD, ProxyConfig.None)
                ProxyManager.setConfig(ProxyScope.TRANSLATION, ProxyConfig.None)
                ProxyManager.setMirror(null)
                val gateway = createInMemoryNetworkGateway(FakeMonotonicClock(initialMonotonicMs = 1_000L))
                GatewayNetworkGenerationBridge(
                    gateway = gateway,
                    scope = scope,
                    logger = NoopLogger,
                )
                val beforeProxyChange = gateway.networkGeneration

                ProxyManager.setConfig(ProxyScope.DISCOVERY, ProxyConfig.Http(host = "127.0.0.1", port = 8080))
                withTimeout(2_000L) {
                    while (gateway.networkGeneration == beforeProxyChange) delay(5L)
                }
                val afterProxyChange = gateway.networkGeneration
                assertTrue(afterProxyChange > beforeProxyChange)

                ProxyManager.setMirror(
                    MirrorActive(
                        template = "https://mirror.example/{owner}/{repo}",
                        trafficKinds = setOf(TrafficKind.RELEASE_ASSET),
                    ),
                )
                withTimeout(2_000L) {
                    while (gateway.networkGeneration == afterProxyChange) delay(5L)
                }
                assertTrue(gateway.networkGeneration > afterProxyChange)
            } finally {
                scope.cancel()
                ProxyScope.entries.forEach { ProxyManager.setConfig(it, savedConfigs.getValue(it)) }
                ProxyManager.setMirror(savedMirror)
            }
        }

    @Test
    fun first_signal_is_not_lost_when_the_bridge_launch_has_not_run_yet() {
        val savedConfigs = ProxyScope.entries.associateWith { ProxyManager.configFlow(it).value }
        val savedMirror = ProxyManager.currentMirror()
        val dispatcher = QueuedDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            ProxyScope.entries.forEach { ProxyManager.setConfig(it, ProxyConfig.None) }
            ProxyManager.setMirror(null)
            val gateway = GenerationGateway()
            GatewayNetworkGenerationBridge(
                gateway = gateway,
                scope = scope,
                logger = NoopLogger,
            )
            val before = gateway.generation

            ProxyManager.setConfig(ProxyScope.DISCOVERY, ProxyConfig.Http(host = "127.0.0.1", port = 8080))
            dispatcher.runAll()

            assertEquals(before + 1, gateway.generation)
            assertEquals("proxyOrMirrorChanged", gateway.reasons.lastOrNull())
        } finally {
            scope.cancel()
            dispatcher.runAll()
            ProxyScope.entries.forEach { ProxyManager.setConfig(it, savedConfigs.getValue(it)) }
            ProxyManager.setMirror(savedMirror)
        }
    }

    @Test
    @Suppress("LongMethod")
    fun tweaks_max_concurrent_requests_updates_gateway_live_without_loosening_single_host_cap() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val reporter = RecordingDiagnosticReporter()
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val credentials = CredentialGenerationTracker(FakeTokenStore("gho_tok"), FakeHostTokenRepository())
            val gateway =
                DefaultNetworkGateway(
                    cooldownSource = DefaultEgressCooldownSource(FakeRateLimitRepository(), credentials, clock),
                    monotonicClock = clock,
                    reporter = reporter,
                    scope = scope,
                )
            val maxThreadsFlow = MutableStateFlow(DEFAULT_MAX_CONCURRENT_REQUESTS)
            val fakeTweaks = createFakeTweaksRepository(maxThreadsFlow)
            try {
                GatewayNetworkGenerationBridge(
                    gateway = gateway,
                    scope = scope,
                    logger = NoopLogger,
                    tweaksRepository = fakeTweaks,
                )

                maxThreadsFlow.value = 1
                withTimeout(2_000L) { while (gateway.config.globalMaxConcurrent != 1) delay(5L) }
                assertEquals(1, gateway.config.globalMaxConcurrent)
                assertEquals(NetworkGatewayConfig.DEFAULT_HOST_MAX, gateway.config.hostMaxConcurrent)
                assertEquals(NetworkGatewayConfig.DEFAULT_SOURCE_MAX, gateway.config.sourceMaxConcurrent)

                maxThreadsFlow.value = 32
                withTimeout(2_000L) { while (gateway.config.globalMaxConcurrent != 32) delay(5L) }
                assertEquals(32, gateway.config.globalMaxConcurrent)
                assertEquals(NetworkGatewayConfig.DEFAULT_HOST_MAX, gateway.config.hostMaxConcurrent)
                assertEquals(NetworkGatewayConfig.DEFAULT_SOURCE_MAX, gateway.config.sourceMaxConcurrent)

                // Warm channels to Normal so per-host caps (3) are tested instead of cold-start Cautious(1).
                val ghEgress =
                    NetworkEgress(
                        host = "api.github.com",
                        credentialGroup = "github:auth#1",
                        trafficClass = NetworkTrafficClass.Metadata,
                        source = NetworkSource.Browse,
                        sourceKey = "github-core",
                    )
                repeat(ChannelGate.CLEAN_SUCCESSES_FOR_NORMAL) { step ->
                    gateway.reportSignal(ghEgress, AdapterSignal.Ok, NetworkAttemptContext(operationId = "warm-gh-$step", owner = "tests"))
                }
                val multiHosts = (0 until 6).map { "forge-$it.example" }
                multiHosts.forEach { host ->
                    val warmEgress =
                        NetworkEgress(
                            host = host,
                            credentialGroup = "forgejo:$host",
                            trafficClass = NetworkTrafficClass.Metadata,
                            source = NetworkSource.Browse,
                            sourceKey = "forgejo:$host",
                        )
                    repeat(ChannelGate.CLEAN_SUCCESSES_FOR_NORMAL) { step ->
                        gateway.reportSignal(
                            warmEgress,
                            AdapterSignal.Ok,
                            NetworkAttemptContext(operationId = "warm-$host-$step", owner = "tests"),
                        )
                    }
                }

                // Single host api.github.com must stay capped at <= 3 even when globalMaxConcurrent = 32.
                val ghActive = AtomicInteger(0)
                val ghPeak = AtomicInteger(0)
                val ghJobs =
                    (0 until 8).map { idx ->
                        async(Dispatchers.Default) {
                            gateway.withLease(
                                egress = ghEgress,
                                context =
                                    NetworkAttemptContext(
                                        operationId = "gh-$idx",
                                        owner = "tests",
                                        demand = zed.rainxch.core.domain.scheduling.TaskDemand.ForegroundNeeded,
                                    ),
                            ) {
                                val now = ghActive.incrementAndGet()
                                ghPeak.accumulateAndGet(now, ::maxOf)
                                try {
                                    delay(30L)
                                } finally {
                                    ghActive.decrementAndGet()
                                }
                            }
                        }
                    }
                ghJobs.awaitAll()
                assertTrue(ghPeak.get() <= 3, "Single-host api.github.com peak must stay <= 3, got ${ghPeak.get()}")

                // Across 6 distinct healthy hosts (1 InteractiveUi + 2 BatchScan per host = 18 total),
                // total concurrency must exceed default 12 when globalMaxConcurrent = 32.
                val multiActive = AtomicInteger(0)
                val multiPeak = AtomicInteger(0)
                val reachedOver12 = CompletableDeferred<Unit>()
                val releaseMulti = CompletableDeferred<Unit>()
                val multiJobs =
                    (0 until 18).map { idx ->
                        val host = multiHosts[idx % multiHosts.size]
                        val isUi = idx < multiHosts.size
                        async(Dispatchers.Default) {
                            gateway.withLease(
                                egress =
                                    NetworkEgress(
                                        host = host,
                                        credentialGroup = "forgejo:$host",
                                        trafficClass = NetworkTrafficClass.Metadata,
                                        source = NetworkSource.Browse,
                                        sourceKey = "forgejo:$host",
                                    ),
                                context =
                                    NetworkAttemptContext(
                                        operationId = "multi-$idx",
                                        owner = "tests",
                                        demand =
                                            if (isUi) {
                                                zed.rainxch.core.domain.scheduling.TaskDemand.ForegroundNeeded
                                            } else {
                                                zed.rainxch.core.domain.scheduling.TaskDemand.NormalProgress
                                            },
                                    ),
                            ) {
                                val now = multiActive.incrementAndGet()
                                val peak = multiPeak.accumulateAndGet(now, ::maxOf)
                                if (peak > 12) reachedOver12.complete(Unit)
                                try {
                                    releaseMulti.await()
                                } finally {
                                    multiActive.decrementAndGet()
                                }
                            }
                        }
                    }
                withTimeout(3_000L) { reachedOver12.await() }
                releaseMulti.complete(Unit)
                multiJobs.awaitAll()
                assertTrue(multiPeak.get() > 12, "Multi-host concurrency at cap=32 must exceed 12, got ${multiPeak.get()}")

                maxThreadsFlow.value = 6
                withTimeout(2_000L) { while (gateway.config.globalMaxConcurrent != 6) delay(5L) }
                assertEquals(6, gateway.config.globalMaxConcurrent)

                val configRejections =
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .filter { it.fallbackKind == "ConfigRejected" }
                assertEquals(0, configRejections.size, "Hot-updating 1 -> 32 -> 6 must produce 0 ConfigRejected")
            } finally {
                scope.cancel()
            }
        }

    private fun createFakeTweaksRepository(maxThreadsFlow: MutableStateFlow<Int>): TweaksRepository =
        Proxy.newProxyInstance(
            TweaksRepository::class.java.classLoader,
            arrayOf(TweaksRepository::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getMaxConcurrentRequests" -> {
                    maxThreadsFlow as Flow<Int>
                }

                "setMaxConcurrentRequests" -> {
                    val value = (args?.firstOrNull() as? Int) ?: DEFAULT_MAX_CONCURRENT_REQUESTS
                    maxThreadsFlow.value = value
                    Unit
                }

                else -> {
                    throw UnsupportedOperationException("Unexpected call: ${method.name}")
                }
            }
        } as TweaksRepository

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

    private class GenerationGateway : NetworkGateway {
        override val config = NetworkGatewayConfig()
        override val availabilitySignals: SharedFlow<Unit> = MutableSharedFlow()
        override val statusFlow: StateFlow<GatewayUiStatus> = MutableStateFlow(GatewayUiStatus())
        var generation = 0
        val reasons = mutableListOf<String>()
        override val networkGeneration: Long get() = generation.toLong()

        override suspend fun admit(
            egress: NetworkEgress,
            context: NetworkAttemptContext,
        ): NetworkGateway.Admission = throw UnsupportedOperationException()

        override suspend fun release(lease: NetworkGateway.Lease) = Unit

        override suspend fun reportSignal(
            egress: NetworkEgress,
            signal: AdapterSignal,
            context: NetworkAttemptContext?,
        ) = Unit

        override suspend fun acquireAuthFreeze(
            scope: AuthFreezeLease.Scope,
            timeoutMs: Long,
        ): AuthFreezeLease = throw UnsupportedOperationException()

        override suspend fun onNetworkGenerationChanged() {
            generation += 1
        }

        override suspend fun notifyNetworkChanged(reason: String) {
            reasons += reason
            generation += 1
        }

        override suspend fun resetSoftState() = Unit

        override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = false
    }
}
