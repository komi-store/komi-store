package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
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
