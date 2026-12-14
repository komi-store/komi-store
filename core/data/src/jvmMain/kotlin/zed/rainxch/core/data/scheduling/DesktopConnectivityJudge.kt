package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.NetworkInterface
import java.util.Collections

class DesktopConnectivityJudge : ConnectivityJudge {
    override suspend fun judge(): ConnectivityJudge.Verdict =
        withContext(Dispatchers.IO) {
            try {
                val interfaces =
                    NetworkInterface.getNetworkInterfaces()?.let { Collections.list(it) }.orEmpty()
                val online =
                    interfaces.any { networkInterface ->
                        networkInterface.isUp &&
                            !networkInterface.isLoopback &&
                            networkInterface.hasNonLoopbackAddress()
                    }
                if (online) ConnectivityJudge.Verdict.Online else ConnectivityJudge.Verdict.Offline
            } catch (_: IOException) {
                // A failed interface query is not proof of being offline; keep the gateway's neutral verdict.
                ConnectivityJudge.Verdict.Online
            }
        }

    private fun NetworkInterface.hasNonLoopbackAddress(): Boolean =
        Collections.list(inetAddresses).any { address ->
            !address.isLoopbackAddress && !address.isAnyLocalAddress && !address.isMulticastAddress
        }
}
