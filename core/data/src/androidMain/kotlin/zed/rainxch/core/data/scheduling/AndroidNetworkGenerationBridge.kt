package zed.rainxch.core.data.scheduling

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import zed.rainxch.core.domain.logging.KomiStoreLogger

// Turns a real Android internet reconnect into a gateway network-generation advance, clearing
// offline locks and ban/cooldown pools from the previous network path. The initial callback for
// the already-connected default network is ignored; only a false-to-true internet transition fires.
@Suppress("TooGenericExceptionCaught")
internal class AndroidNetworkGenerationBridge(
    context: Context,
    private val gateway: NetworkGateway,
    private val appScope: CoroutineScope,
    private val logger: KomiStoreLogger,
) {
    private val connectivityManager: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)

    @Volatile
    private var hadInternet = false

    @Volatile
    private var registered = false

    private val callback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                updateInternetState(network, capabilities = null)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                updateInternetState(network, networkCapabilities)
            }

            override fun onLost(network: Network) {
                hadInternet = false
            }
        }

    init {
        register()
        appScope.coroutineContext[Job]?.invokeOnCompletion { unregister() }
    }

    private fun register() {
        val manager = connectivityManager ?: return
        hadInternet = manager.activeNetwork?.let(::hasInternet) == true
        runCatching { manager.registerDefaultNetworkCallback(callback) }
            .onSuccess { registered = true }
            .onFailure { logger.warn("Failed to register network generation callback", it) }
    }

    private fun unregister() {
        if (!registered) return
        registered = false
        connectivityManager?.let { manager ->
            runCatching { manager.unregisterNetworkCallback(callback) }
                .onFailure { logger.warn("Failed to unregister network generation callback", it) }
        }
    }

    private fun updateInternetState(
        network: Network,
        capabilities: NetworkCapabilities?,
    ) {
        val effectiveCapabilities = capabilities ?: connectivityManager?.getNetworkCapabilities(network)
        val hasInternet =
            effectiveCapabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        if (hasInternet && !hadInternet) {
            notifyGateway()
        }
        hadInternet = hasInternet
    }

    private fun hasInternet(network: Network): Boolean =
        connectivityManager
            ?.getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

    private fun notifyGateway() {
        appScope.launch {
            try {
                gateway.notifyNetworkChanged("androidNetworkChanged")
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                logger.warn("Android network generation advance failed", failure)
            }
        }
    }
}
