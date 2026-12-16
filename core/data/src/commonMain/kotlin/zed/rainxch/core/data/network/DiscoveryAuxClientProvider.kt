package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zed.rainxch.core.domain.model.settings.ProxyConfig
import kotlin.concurrent.Volatile

// Discovery-scoped auxiliary HTTP client provider replacing bare HttpClient {} instances and
// static ProxyConfig.System clients; rebuilds under Mutex without hidden multi-layer retries.
class DiscoveryAuxClientProvider private constructor(
    initialClient: HttpClient,
    private val ownsScope: Boolean,
    private val scope: CoroutineScope?,
    private val clientBuilder: ((ProxyConfig) -> HttpClient)?,
) {
    constructor(
        proxyConfigFlow: StateFlow<ProxyConfig>,
        appScope: CoroutineScope? = null,
    ) : this(
        initialClient = buildClient(proxyConfigFlow.value),
        ownsScope = appScope == null,
        scope = appScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default),
        clientBuilder = ::buildClient,
    ) {
        val targetScope = scope ?: return
        proxyConfigFlow
            .drop(1)
            .distinctUntilChanged()
            .onEach { config ->
                rebuild(config)
            }.launchIn(targetScope)
    }

    private val rebuildMutex = Mutex()

    @Volatile
    private var currentClient: HttpClient = initialClient

    val client: HttpClient get() = currentClient

    private suspend fun rebuild(config: ProxyConfig) {
        val builder = clientBuilder ?: return
        rebuildMutex.withLock {
            val replacement = builder(config)
            val previous = currentClient
            currentClient = replacement
            previous.close()
        }
    }

    fun close() {
        currentClient.close()
        if (ownsScope) {
            scope?.cancel()
        }
    }

    companion object {
        private const val REQUEST_TIMEOUT_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 5_000L
        private const val SOCKET_TIMEOUT_MS = 10_000L

        fun fixed(client: HttpClient): DiscoveryAuxClientProvider =
            DiscoveryAuxClientProvider(
                initialClient = client,
                ownsScope = false,
                scope = null,
                clientBuilder = null,
            )

        private fun buildClient(config: ProxyConfig): HttpClient =
            createPlatformHttpClient(config).config {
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
