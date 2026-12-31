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
import zed.rainxch.core.data.network.ProxyBoundHttpClient
import zed.rainxch.core.data.network.createPlatformHttpClient
import zed.rainxch.core.domain.model.settings.ProxyConfig

// Token-free health probe for the channel gate: HEAD only over the Discovery proxy config, no
// credentials beyond the shared User-Agent, any HTTP status counts as reachable.
internal class TokenFreeChannelProber(
    proxyConfigFlow: StateFlow<ProxyConfig?>,
    appScope: CoroutineScope,
    clientFactory: (ProxyConfig) -> HttpClient = ::buildProbeClient,
) : ChannelGate.Prober {
    private val boundClient =
        ProxyBoundHttpClient(
            proxyConfigFlow = proxyConfigFlow,
            externalScope = appScope,
            lazy = true,
            buildPendingClient = {
                createPlatformHttpClient(proxyConfigFlow).config { configureTokenFreeProbe() }
            },
            buildClient = clientFactory,
        )

    @Suppress("TooGenericExceptionCaught", "SwallowedException", "ReturnCount")
    override suspend fun probe(host: String): Boolean {
        repeat(MAX_PROBE_ATTEMPTS) {
            val client = boundClient.client
            try {
                val response = client.head("https://$host/")
                return response.status.value > 0
            } catch (e: CancellationException) {
                // A replaced client cancels its in-flight call without cancelling this probe's
                // caller; only propagate cancellation that genuinely targets the caller and retry
                // on the replacement instead of reporting a fake probe failure.
                currentCoroutineContext().ensureActive()
                if (boundClient.currentOrNull() === client) return false
            } catch (_: Exception) {
                if (boundClient.currentOrNull() === client) return false
            }
        }
        return false
    }

    fun close() {
        boundClient.close()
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
