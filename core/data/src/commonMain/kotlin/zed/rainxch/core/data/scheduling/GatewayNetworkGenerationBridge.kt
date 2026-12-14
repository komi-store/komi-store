package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import zed.rainxch.core.data.network.MirrorActive
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope

// Proxies and the active mirror change the effective network path. Advance the gateway
// generation so offline locks, cooldowns and ban pools from the old path are discarded
// immediately instead of waiting for another failed request.
@Suppress("TooGenericExceptionCaught")
internal class GatewayNetworkGenerationBridge(
    private val gateway: NetworkGateway,
    scope: CoroutineScope,
    private val logger: KomiStoreLogger,
) {
    init {
        scope.launch {
            combine(
                ProxyManager.configFlow(ProxyScope.DISCOVERY),
                ProxyManager.configFlow(ProxyScope.DOWNLOAD),
                ProxyManager.configFlow(ProxyScope.TRANSLATION),
                ProxyManager.mirrorFlow,
            ) { discovery, download, translation, mirror ->
                ProxySnapshot(discovery, download, translation, mirror)
            }.drop(1)
                .distinctUntilChanged()
                .collect {
                    try {
                        gateway.onNetworkGenerationChanged()
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        logger.warn("Gateway network-generation bridge failed", failure)
                    }
                }
        }
    }

    private data class ProxySnapshot(
        val discovery: ProxyConfig,
        val download: ProxyConfig,
        val translation: ProxyConfig,
        val mirror: MirrorActive?,
    )
}
