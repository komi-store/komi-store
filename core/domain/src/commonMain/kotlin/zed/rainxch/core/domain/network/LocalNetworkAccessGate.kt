package zed.rainxch.core.domain.network

enum class LocalNetworkAccessResult {
    Granted,
    Denied,
    DeniedPermanently,
}

fun interface LocalNetworkAccessGate {
    suspend fun ensureAccessForHost(hostOrUrl: String): LocalNetworkAccessResult
}
