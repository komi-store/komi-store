package zed.rainxch.core.data.scheduling

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.domain.logging.KomiStoreLogger

// Turns a real Android default-network switch, internet/validation recovery, or physical
// network restoration behind a VPN into a gateway network-generation advance, clearing offline
// locks and ban/cooldown pools from the previous network path. The initial callback for the
// already-connected default network is seeded away; the physical callback fills the gap when the
// VPN default handle never changes while Wi-Fi/cellular disappears and comes back.
// ACCESS_NETWORK_STATE is declared in both the core/data and androidApp manifests.
@SuppressLint("MissingPermission")
@Suppress("TooGenericExceptionCaught")
internal class AndroidNetworkGenerationBridge(
    context: Context,
    private val gateway: NetworkGateway,
    private val appScope: CoroutineScope,
    private val logger: KomiStoreLogger,
    private val elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val connectivityManager: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)
    private val state = AndroidNetworkGenerationStateMachine<Network>()
    private val physicalLock = Any()
    private val physicalNetworks = mutableSetOf<Network>()
    private val notifyLock = Any()
    private var lastNotifyElapsedMs: Long? = null

    @Volatile
    private var defaultRegistered = false

    @Volatile
    private var physicalRegistered = false

    private val callback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val capabilities = connectivityManager?.getNetworkCapabilities(network)
                val iface = connectivityManager?.getLinkProperties(network)?.interfaceName
                val advanced =
                    if (capabilities == null) {
                        state.onAvailable(network, interfaceName = iface)
                    } else {
                        state.onAvailable(
                            network = network,
                            hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                            isValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                            isVpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                            physicalTransportMask = physicalTransportMaskOf(capabilities),
                            interfaceName = iface,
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
                        isVpn = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                        physicalTransportMask = physicalTransportMaskOf(networkCapabilities),
                    )
                if (advanced) notifyGateway()
            }

            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: LinkProperties,
            ) {
                if (state.onLinkPropertiesChanged(network, linkProperties.interfaceName)) {
                    notifyGateway()
                }
            }

            override fun onLost(network: Network) {
                // A stale callback for an old network must not clear the new network's state.
                state.onLost(network)
            }
        }

    private val physicalCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                updatePhysicalNetwork(network, available = true, capabilities = connectivityManager?.getNetworkCapabilities(network))
            }

            override fun onLost(network: Network) {
                updatePhysicalNetwork(network, available = false, capabilities = null)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                updatePhysicalNetwork(network, available = true, capabilities = networkCapabilities)
            }
        }

    init {
        seedInitialState()
        seedPhysicalState()
        register()
        appScope.coroutineContext[Job]?.invokeOnCompletion { unregister() }
    }

    private fun seedInitialState() {
        val manager = connectivityManager ?: return
        val network = manager.activeNetwork
        val capabilities = network?.let(manager::getNetworkCapabilities)
        val iface = network?.let(manager::getLinkProperties)?.interfaceName
        state.seed(
            network = network,
            hasInternet = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
            isValidated = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            isVpn = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true,
            physicalTransportMask = capabilities?.let(::physicalTransportMaskOf) ?: 0,
            interfaceName = iface,
        )
    }

    private fun seedPhysicalState() {
        val manager = connectivityManager ?: return
        val initial =
            runCatching {
                val activeNetwork = manager.activeNetwork
                val capabilities = activeNetwork?.let(manager::getNetworkCapabilities)
                if (
                    activeNetwork != null &&
                    capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                ) {
                    setOf(activeNetwork)
                } else {
                    emptySet()
                }
            }.getOrDefault(emptySet())
        synchronized(physicalLock) {
            physicalNetworks.clear()
            physicalNetworks += initial
            state.seedPhysicalNetworks(physicalNetworks.toSet())
        }
    }

    private fun updatePhysicalNetwork(
        network: Network,
        available: Boolean,
        capabilities: NetworkCapabilities?,
    ) {
        val stillPhysical =
            available &&
                capabilities?.let { caps ->
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                } != false
        val advanced =
            synchronized(physicalLock) {
                if (stillPhysical) physicalNetworks.add(network) else physicalNetworks.remove(network)
                state.onPhysicalNetworksChanged(physicalNetworks.toSet())
            }
        if (advanced) notifyGateway()
    }

    private fun register() {
        val manager = connectivityManager ?: return
        runCatching { manager.registerDefaultNetworkCallback(callback) }
            .onSuccess { defaultRegistered = true }
            .onFailure { logger.warn("Failed to register network generation callback", it) }
        runCatching {
            manager.registerNetworkCallback(
                NetworkRequest
                    .Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build(),
                physicalCallback,
            )
        }.onSuccess { physicalRegistered = true }
            .onFailure { logger.warn("Failed to register physical network generation callback", it) }
    }

    private fun unregister() {
        val manager = connectivityManager
        if (defaultRegistered) {
            defaultRegistered = false
            manager?.let { target ->
                runCatching { target.unregisterNetworkCallback(callback) }
                    .onFailure { logger.warn("Failed to unregister network generation callback", it) }
            }
        }
        if (physicalRegistered) {
            physicalRegistered = false
            manager?.let { target ->
                runCatching { target.unregisterNetworkCallback(physicalCallback) }
                    .onFailure { logger.warn("Failed to unregister physical network generation callback", it) }
            }
        }
    }

    private fun notifyGateway() {
        ProxyManager.clearAllStickyRoutes()
        val nowMs = elapsedRealtimeMs()
        synchronized(notifyLock) {
            val previous = lastNotifyElapsedMs
            if (previous != null && nowMs - previous in 0 until NETWORK_CHANGE_MERGE_WINDOW_MS) return
            lastNotifyElapsedMs = nowMs
        }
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

    private fun physicalTransportMaskOf(capabilities: NetworkCapabilities): Int {
        var mask = 0
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask = mask or MASK_WIFI
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask = mask or MASK_CELLULAR
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) mask = mask or MASK_ETHERNET
        return mask
    }

    private companion object {
        const val NETWORK_CHANGE_MERGE_WINDOW_MS = 500L
        const val MASK_WIFI = 1 shl 0
        const val MASK_CELLULAR = 1 shl 1
        const val MASK_ETHERNET = 1 shl 2
    }
}
