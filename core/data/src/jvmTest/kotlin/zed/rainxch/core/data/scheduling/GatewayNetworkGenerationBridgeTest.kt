package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.network.MirrorActive
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.repository.NoopLogger
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import kotlin.test.Test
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
}
