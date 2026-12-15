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

// Turns a real Android default-network switch or internet/validation recovery into a gateway
// network-generation advance, clearing offline locks and ban/cooldown pools from the previous
// network path. The initial callback for the already-connected default network is seeded away.
@Suppress("TooGenericExceptionCaught")
internal class AndroidNetworkGenerationBridge(
    context: Context,
    private val gateway: NetworkGateway,
    private val appScope: CoroutineScope,
    private val logger: KomiStoreLogger,
) {
    private val connectivityManager: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)
    private val state = AndroidNetworkGenerationStateMachine<Network>()

    @Volatile
    private var registered = false

    private val callback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val capabilities = connectivityManager?.getNetworkCapabilities(network)
                val advanced =
                    if (capabilities == null) {
                        state.onAvailable(network)
                    } else {
                        state.onAvailable(
                            network = network,
                            hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                            isValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                        )
                    }
                if (advanced) notifyGateway()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                val advanced =
                    state.onCapabilitiesChanged(
                        network = network,
                        hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                        isValidated =
                            networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    )
                if (advanced) notifyGateway()
            }

            override fun onLost(network: Network) {
                // A stale callback for an old network must not clear the new network's state.
                state.onLost(network)
            }
        }

    init {
        seedInitialState()
        register()
        appScope.coroutineContext[Job]?.invokeOnCompletion { unregister() }
    }

    private fun seedInitialState() {
        val manager = connectivityManager ?: return
        val network = manager.activeNetwork
        val capabilities = network?.let(manager::getNetworkCapabilities)
        state.seed(
            network = network,
            hasInternet = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
            isValidated = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
        )
    }

    private fun register() {
        val manager = connectivityManager ?: return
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
