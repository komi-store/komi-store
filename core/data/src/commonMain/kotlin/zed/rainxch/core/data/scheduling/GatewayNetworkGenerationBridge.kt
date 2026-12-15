package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.domain.logging.KomiStoreLogger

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
            ProxyManager.networkChangeSignal
                .drop(1)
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
}
