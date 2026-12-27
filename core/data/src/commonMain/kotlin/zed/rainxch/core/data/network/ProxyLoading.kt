package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.domain.model.settings.ProxyConfig
import kotlin.time.Duration.Companion.seconds

private val PROXY_LOAD_TIMEOUT = 2.seconds

internal suspend fun StateFlow<ProxyConfig?>.awaitLoaded(): ProxyConfig =
    withTimeoutOrNull(PROXY_LOAD_TIMEOUT) { filterNotNull().first() } ?: ProxyConfig.System

fun createPlatformHttpClient(proxyConfigFlow: StateFlow<ProxyConfig?>): HttpClient {
    val loaded = proxyConfigFlow.value ?: return HttpClient(ProxyLoadingEngine(proxyConfigFlow)) {}
    return createPlatformHttpClient(loaded)
}

// Holds requests until the saved proxy has loaded, then sends them through it. Only the first
// request waits out the timeout: the others queue behind it and share the engine it builds.
private class ProxyLoadingEngine(
    private val proxyConfigFlow: StateFlow<ProxyConfig?>,
) : HttpClientEngineBase("proxy-loading") {
    override val config = HttpClientEngineConfig()
    override val supportedCapabilities = setOf(HttpTimeoutCapability)

    private val mutex = Mutex()
    private var loadedEngine: HttpClientEngine? = null

    @InternalAPI
    override suspend fun execute(data: HttpRequestData): HttpResponseData = awaitEngine().execute(data)

    private suspend fun awaitEngine(): HttpClientEngine =
        mutex.withLock {
            loadedEngine
                ?: createPlatformHttpClient(proxyConfigFlow.awaitLoaded()).engine.also { loadedEngine = it }
        }
}
