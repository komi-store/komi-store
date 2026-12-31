package zed.rainxch.core.data.network

import java.net.InetAddress

// Prevents OkHttp from querying local DNS for hostnames tunneled through a SOCKS5 proxy.
// IP literals are parsed directly without DNS; domain names receive a placeholder address
// carrying the original hostname so Socks5AuthSocketFactory sends ATYP_DOMAIN to the proxy.
internal object Socks5RemoteDns {
    fun lookup(hostname: String): List<InetAddress> {
        val trimmed = hostname.trim().removePrefix("[").removeSuffix("]")
        val address =
            if (isIpLiteral(trimmed)) {
                InetAddress.getByName(trimmed)
            } else {
                InetAddress.getByAddress(hostname, ByteArray(IPV4_PLACEHOLDER_BYTES))
            }
        return listOf(address)
    }

    private fun isIpLiteral(value: String): Boolean = isIpv4Literal(value) || isIpv6Literal(value)

    private fun isIpv4Literal(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == IPV4_PARTS &&
            parts.all { part ->
                val parsed = part.toIntOrNull()
                parsed != null && parsed in 0..MAX_IPV4_OCTET
            }
    }

    private fun isIpv6Literal(value: String): Boolean =
        value.contains(':') &&
            value.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' || ch == ':' || ch == '.' }

    private const val IPV4_PLACEHOLDER_BYTES = 4
    private const val IPV4_PARTS = 4
    private const val MAX_IPV4_OCTET = 255
}
