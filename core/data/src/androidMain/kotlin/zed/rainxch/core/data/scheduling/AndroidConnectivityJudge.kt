package zed.rainxch.core.data.scheduling

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

// Reads active-network capabilities; requires ACCESS_NETWORK_STATE, declared in both the
// core/data and androidApp manifests.
class AndroidConnectivityJudge(
    context: Context,
) : ConnectivityJudge {
    private val connectivityManager: ConnectivityManager? =
        context.getSystemService(ConnectivityManager::class.java)

    @SuppressLint("MissingPermission")
    override suspend fun judge(): ConnectivityJudge.Verdict {
        val manager = connectivityManager ?: return ConnectivityJudge.Verdict.Offline
        val capabilities =
            manager.activeNetwork?.let { network -> manager.getNetworkCapabilities(network) }
        return if (capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true) {
            ConnectivityJudge.Verdict.Online
        } else {
            ConnectivityJudge.Verdict.Offline
        }
    }
}
