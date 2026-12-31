package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import zed.rainxch.core.domain.model.settings.ProxyConfig

// Discovery-scoped auxiliary HTTP client provider replacing bare HttpClient {} instances and
// static ProxyConfig.System clients; hot-swaps via ProxyBoundHttpClient without hidden retries.
class DiscoveryAuxClientProvider private constructor(
    private val boundClient: ProxyBoundHttpClient,
) {
    constructor(
        proxyConfigFlow: StateFlow<ProxyConfig?>,
        appScope: CoroutineScope? = null,
    ) : this(
        boundClient =
            ProxyBoundHttpClient(
                proxyConfigFlow = proxyConfigFlow,
                externalScope = appScope,
                buildPendingClient = { configureClient(createPlatformHttpClient(proxyConfigFlow)) },
                buildClient = { config -> configureClient(createPlatformHttpClient(config)) },
            ),
    )

    val client: HttpClient get() = boundClient.client

    fun close() {
        boundClient.close()
    }

    companion object {
        private const val REQUEST_TIMEOUT_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 5_000L
        private const val SOCKET_TIMEOUT_MS = 10_000L

        fun fixed(client: HttpClient): DiscoveryAuxClientProvider =
            DiscoveryAuxClientProvider(boundClient = ProxyBoundHttpClient.fixed(client))

        private fun configureClient(baseClient: HttpClient): HttpClient =
            baseClient.config {
                install(HttpTimeout) {
                    requestTimeoutMillis = REQUEST_TIMEOUT_MS
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = SOCKET_TIMEOUT_MS
                }
                defaultRequest {
                    header(HttpHeaders.UserAgent, "GithubStore/1.0 (KMP)")
                }
                expectSuccess = false
            }
    }
}
