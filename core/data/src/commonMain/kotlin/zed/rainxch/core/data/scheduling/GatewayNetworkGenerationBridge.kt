package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.repository.TweaksRepository

// Proxies and the active mirror change the effective network path. Advance the gateway
// generation so offline locks, cooldowns and ban pools from the old path are discarded
// immediately instead of waiting for another failed request. Also binds user-configured
// global request concurrency (1..32) live into NetworkGatewayConfig.
@Suppress("TooGenericExceptionCaught")
internal class GatewayNetworkGenerationBridge(
    private val gateway: NetworkGateway,
    scope: CoroutineScope,
    private val logger: KomiStoreLogger,
    tweaksRepository: TweaksRepository? = null,
) {
    init {
        // Anchor before launch: under Dispatchers.IO the collector may not start before a
        // bootstrap/config write lands, and StateFlow would then conflate that first change into
        // the initial value that drop(1) discards.
        val initialSignal = ProxyManager.networkChangeSignal.value
        scope.launch {
            ProxyManager.networkChangeSignal
                .filter { it != initialSignal }
                .distinctUntilChanged()
                .collect {
                    try {
                        gateway.notifyNetworkChanged(ProxyManager.lastNetworkChangeReason)
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        logger.warn("Gateway network-generation bridge failed", failure)
                    }
                }
        }
        if (tweaksRepository != null) {
            scope.launch { observeMaxConcurrentRequests(tweaksRepository) }
        }
    }

    private suspend fun observeMaxConcurrentRequests(tweaksRepository: TweaksRepository) {
        try {
            tweaksRepository
                .getMaxConcurrentRequests()
                .map { it.coerceIn(1, NetworkGatewayConfig.MAX_GLOBAL_CONCURRENCY_CAP) }
                .distinctUntilChanged()
                .collect { targetGlobal ->
                    try {
                        val current = gateway.config
                        if (current.globalMaxConcurrent != targetGlobal) {
                            gateway.updateConfig(
                                current.copy(
                                    globalMaxConcurrent = targetGlobal,
                                    version = current.version + 1,
                                ),
                            )
                        }
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        logger.warn("Gateway concurrency bridge update failed", failure)
                    }
                }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            logger.warn("Gateway concurrency bridge flow failed", failure)
        }
    }
}
