package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.flow.StateFlow
import zed.rainxch.core.domain.model.settings.ProxyConfig

class InsecureHttpNotAllowedException :
    RuntimeException("Plain http needs the allow-insecure-HTTP setting and a server on the local network")

class TranslationClientProvider(
    proxyConfigFlow: StateFlow<ProxyConfig?>,
) {
    private val boundClient =
        ProxyBoundHttpClient(
            proxyConfigFlow = proxyConfigFlow,
            buildPendingClient = { configureClient(createPlatformHttpClient(proxyConfigFlow)) },
            buildClient = { config -> configureClient(createPlatformHttpClient(config)) },
        )

    private val localHttpClient =
        lazy {
            configureClient(
                HttpClient(CIO) {
                    followRedirects = false
                    engine { dnsResolver = { host -> LocalNetworkHostResolver.localAddressesOf(host) } }
                },
            )
        }

    val client: HttpClient get() = boundClient.client

    // Android refuses plain http for the whole app. CIO opens its own sockets and skips that check, so its
    // resolver only ever returns addresses on the user's own network. It connects without the proxy.
    suspend fun clientFor(
        url: String,
        allowInsecureHttp: Boolean,
    ): HttpClient {
        if (url.startsWith("https://", ignoreCase = true)) return client
        val host =
            url
                .takeIf { allowInsecureHttp && it.startsWith("http://", ignoreCase = true) }
                ?.let(LocalNetworkHostResolver::extractHost)
        if (host == null || LocalNetworkHostResolver.localAddressesOf(host).isEmpty()) {
            throw InsecureHttpNotAllowedException()
        }
        return localHttpClient.value
    }

    fun close() {
        boundClient.close()
        if (localHttpClient.isInitialized()) localHttpClient.value.close()
    }

    private fun configureClient(baseClient: HttpClient): HttpClient =
        baseClient.config {
            install(HttpTimeout) {
                connectTimeoutMillis = CONNECT_TIMEOUT_MS
                socketTimeoutMillis = SOCKET_TIMEOUT_MS
                requestTimeoutMillis = REQUEST_TIMEOUT_MS
            }
        }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val SOCKET_TIMEOUT_MS = 15_000L
        const val REQUEST_TIMEOUT_MS = 30_000L
    }
}
