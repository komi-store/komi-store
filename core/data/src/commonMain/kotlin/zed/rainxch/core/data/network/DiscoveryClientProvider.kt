package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.flow.StateFlow
import zed.rainxch.core.domain.model.settings.ProxyConfig

// For requests to any host: unlike GitHubClientProvider, this client never sends the GitHub token.
class DiscoveryClientProvider(
    private val proxyConfigFlow: StateFlow<ProxyConfig>,
) {
    private var current: Pair<ProxyConfig, HttpClient>? = null

    // Read this for every request. A proxy change closes the client returned before it.
    val client: HttpClient
        @Synchronized get() {
            val config = proxyConfigFlow.value
            val previous = current
            if (previous != null && previous.first == config) return previous.second

            val replacement = buildClient(config)
            current = config to replacement
            previous?.second?.close()
            return replacement
        }

    private fun buildClient(proxyConfig: ProxyConfig): HttpClient =
        createPlatformHttpClient(proxyConfig).config {
            install(HttpTimeout)
            defaultRequest {
                header(HttpHeaders.UserAgent, "GithubStore/1.0 (KMP)")
            }
        }
}
