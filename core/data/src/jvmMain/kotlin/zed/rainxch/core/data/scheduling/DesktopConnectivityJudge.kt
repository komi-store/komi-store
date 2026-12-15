package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

internal data class DesktopInterfaceSnapshot(
    val isUp: Boolean,
    val isLoopback: Boolean,
    val addresses: List<InetAddress>,
)

internal fun DesktopInterfaceSnapshot.isOnline(): Boolean =
    isUp &&
        !isLoopback &&
        addresses.any { address ->
            !address.isLoopbackAddress &&
                !address.isLinkLocalAddress &&
                !address.isAnyLocalAddress &&
                !address.isMulticastAddress
        }

class DesktopConnectivityJudge internal constructor(
    private val interfaceSource: (() -> List<DesktopInterfaceSnapshot>)?,
) : ConnectivityJudge {
    constructor() : this(null)

    override suspend fun judge(): ConnectivityJudge.Verdict =
        withContext(Dispatchers.IO) {
            try {
                val interfaces = interfaceSource?.invoke() ?: enumerateInterfaces()
                val online = interfaces.any { it.isOnline() }
                if (online) ConnectivityJudge.Verdict.Online else ConnectivityJudge.Verdict.Offline
            } catch (_: IOException) {
                // A failed interface query is not proof of being offline; keep the gateway's neutral verdict.
                ConnectivityJudge.Verdict.Online
            }
        }
}

private fun enumerateInterfaces(): List<DesktopInterfaceSnapshot> =
    NetworkInterface.getNetworkInterfaces()?.let { Collections.list(it) }.orEmpty().map { networkInterface ->
        DesktopInterfaceSnapshot(
            isUp = networkInterface.isUp,
            isLoopback = networkInterface.isLoopback,
            addresses = Collections.list(networkInterface.inetAddresses),
        )
    }
