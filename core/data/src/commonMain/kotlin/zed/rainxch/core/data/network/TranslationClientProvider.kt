package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.flow.StateFlow
import zed.rainxch.core.domain.model.settings.ProxyConfig

class TranslationClientProvider(
    proxyConfigFlow: StateFlow<ProxyConfig?>,
) {
    private val boundClient =
        ProxyBoundHttpClient(
            proxyConfigFlow = proxyConfigFlow,
            buildPendingClient = { configureClient(createPlatformHttpClient(proxyConfigFlow)) },
            buildClient = { config -> configureClient(createPlatformHttpClient(config)) },
        )

    val client: HttpClient get() = boundClient.client

    fun close() {
        boundClient.close()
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
