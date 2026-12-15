package zed.rainxch.core.data.scheduling

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zed.rainxch.core.data.network.createPlatformHttpClient
import zed.rainxch.core.domain.model.settings.ProxyConfig
import kotlin.concurrent.Volatile

// Token-free health probe for the channel gate: HEAD only over the Discovery proxy config, no
// credentials beyond the shared User-Agent, any HTTP status counts as reachable.
internal class TokenFreeChannelProber(
    private val proxyConfigFlow: StateFlow<ProxyConfig>,
    appScope: CoroutineScope,
    private val clientFactory: (ProxyConfig) -> HttpClient = ::buildProbeClient,
) : ChannelGate.Prober {
    private val rebuildMutex = Mutex()

    @Volatile
    private var currentClient: HttpClient? = null

    init {
        proxyConfigFlow
            .drop(1)
            .distinctUntilChanged()
            .onEach { config -> rebuild(config) }
            .launchIn(appScope)
    }

    @Suppress("TooGenericExceptionCaught", "SwallowedException", "ReturnCount")
    override suspend fun probe(host: String): Boolean {
        repeat(MAX_PROBE_ATTEMPTS) {
            val client = ensureClient()
            try {
                val response = client.head("https://$host/")
                return response.status.value > 0
            } catch (e: CancellationException) {
                // A replaced client cancels its in-flight call without cancelling this probe's
                // caller; only propagate cancellation that genuinely targets the caller and retry
                // on the replacement instead of reporting a fake probe failure.
                currentCoroutineContext().ensureActive()
                if (currentClient === client) return false
            } catch (_: Exception) {
                if (currentClient === client) return false
            }
        }
        return false
    }

    private suspend fun ensureClient(): HttpClient =
        currentClient ?: rebuildMutex.withLock {
            currentClient ?: clientFactory(proxyConfigFlow.value).also { currentClient = it }
        }

    private suspend fun rebuild(config: ProxyConfig) {
        rebuildMutex.withLock {
            val previous = currentClient ?: return@withLock
            val replacement = clientFactory(config)
            currentClient = replacement
            previous.close()
        }
    }

    fun close() {
        currentClient?.close()
    }

    private companion object {
        const val MAX_PROBE_ATTEMPTS = 2
    }
}

private const val TOKEN_FREE_PROBE_USER_AGENT = "GithubStore/1.0 (KMP)"

// Transport policy for the probe client, kept separate so tests can apply it to a mock engine.
internal fun HttpClientConfig<*>.configureTokenFreeProbe() {
    followRedirects = false
    install(HttpTimeout) {
        requestTimeoutMillis = ChannelGate.PROBE_TIMEOUT_MS
        connectTimeoutMillis = ChannelGate.PROBE_TIMEOUT_MS
        socketTimeoutMillis = ChannelGate.PROBE_TIMEOUT_MS
    }
    defaultRequest {
        header(HttpHeaders.UserAgent, TOKEN_FREE_PROBE_USER_AGENT)
    }
    expectSuccess = false
}

internal fun buildProbeClient(proxyConfig: ProxyConfig): HttpClient =
    createPlatformHttpClient(proxyConfig).config { configureTokenFreeProbe() }
