package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.Url
import io.ktor.http.toURI
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.model.settings.ProxyConfig
import java.net.Proxy
import java.net.ProxySelector

class InsecureHttpNotAllowedException :
    RuntimeException("Plain http needs the allow-insecure-HTTP setting and a local server reached without a system proxy")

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
    // resolver only ever returns addresses on the user's own network. With a system proxy CIO skips the resolver
    // and sends the key and the text to the proxy unencrypted, so those requests are refused.
    suspend fun clientFor(
        url: String,
        allowInsecureHttp: Boolean,
    ): HttpClient {
        if (url.startsWith("https://", ignoreCase = true)) return client
        val host =
            url
                .takeIf { allowInsecureHttp && it.startsWith("http://", ignoreCase = true) }
                ?.let(LocalNetworkHostResolver::extractHost)
        if (host == null || LocalNetworkHostResolver.localAddressesOf(host).isEmpty() || !connectsDirectly(url)) {
            throw InsecureHttpNotAllowedException()
        }
        return localHttpClient.value
    }

    fun close() {
        boundClient.close()
        if (localHttpClient.isInitialized()) localHttpClient.value.close()
    }

    private suspend fun connectsDirectly(
        url: String,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Boolean =
        withContext(ioDispatcher) {
            val uri = runCatching { Url(url).toURI() }.getOrNull() ?: return@withContext false
            ProxySelector
                .getDefault()
                ?.select(uri)
                .orEmpty()
                .all { it.type() == Proxy.Type.DIRECT }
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
