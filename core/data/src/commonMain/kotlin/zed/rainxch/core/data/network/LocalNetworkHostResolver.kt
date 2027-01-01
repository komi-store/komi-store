package zed.rainxch.core.data.network

import io.ktor.http.Url
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.network.isLocalNetworkAddress
import java.net.Inet6Address
import java.net.InetAddress

object LocalNetworkHostResolver {
    private val TEMPLATE_PLACEHOLDER = Regex("""\{[^}]*\}""")

    fun extractHost(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val sanitized = TEMPLATE_PLACEHOLDER.replace(trimmed, "placeholder")
        val normalized =
            when {
                sanitized.contains("://") -> sanitized
                !sanitized.startsWith("[") && sanitized.count { it == ':' } > 1 -> "http://[$sanitized]"
                else -> "http://$sanitized"
            }
        return runCatching { Url(normalized).host }
            .getOrNull()
            ?.removeSurrounding("[", "]")
            ?.lowercase()
            ?.takeIf { it.isNotBlank() }
    }

    // Resolving a .local mDNS name already requires ACCESS_LOCAL_NETWORK on Android 17, so check it
    // before touching InetAddress; all DNS / address resolution stays off the main thread.
    suspend fun isLocalNetworkHost(
        hostOrUrl: String,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Boolean {
        val host = extractHost(hostOrUrl) ?: return false
        return if (host.endsWith(".local")) {
            true
        } else {
            withContext(ioDispatcher) {
                runCatching { InetAddress.getAllByName(host) }
                    .getOrNull()
                    .orEmpty()
                    .any { isLocalNetworkAddress(it.address) }
            }
        }
    }

    suspend fun localAddressesOf(
        host: String,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): List<String> =
        withContext(ioDispatcher) {
            localAddressesIn(runCatching { InetAddress.getAllByName(host) }.getOrNull().orEmpty().toList())
        }

    // IPv4 first: the plain-http client only tries the first address.
    internal fun localAddressesIn(addresses: List<InetAddress>): List<String> =
        addresses
            .filter { it.isLoopbackAddress || isLocalNetworkAddress(it.address) }
            .sortedBy { it is Inet6Address }
            .mapNotNull { it.hostAddress }
}
