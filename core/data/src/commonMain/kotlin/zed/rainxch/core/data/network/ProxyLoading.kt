package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.SetupRequestContext
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.domain.model.settings.ProxyConfig
import kotlin.time.Duration.Companion.seconds

private val PROXY_LOAD_TIMEOUT = 5.seconds

internal suspend fun StateFlow<ProxyConfig?>.awaitLoaded(): ProxyConfig =
    withTimeoutOrNull(PROXY_LOAD_TIMEOUT) { filterNotNull().first() } ?: ProxyConfig.System

fun createPlatformHttpClient(
    proxyConfigFlow: StateFlow<ProxyConfig?>,
    maxRequests: Int? = null,
    maxRequestsPerHost: Int? = null,
    trustUserCertificates: Boolean = false,
): HttpClient {
    val loaded = proxyConfigFlow.value
    if (loaded != null) {
        return createPlatformHttpClient(
            proxyConfig = loaded,
            maxRequests = maxRequests,
            maxRequestsPerHost = maxRequestsPerHost,
            trustUserCertificates = trustUserCertificates,
        )
    }

    val engine = ProxyLoadingEngine(proxyConfigFlow, maxRequests, maxRequestsPerHost, trustUserCertificates)
    return HttpClient(engine) { install(waitForProxy(engine)) }
}

// Waits before the pipeline reaches HttpTimeout, so the wait does not count towards a request's own
// limit. The hold keeps a client that is closed meanwhile open until its waiting requests are done.
// The request continues off its caller's thread: the main thread is busy drawing the first screen.
private fun waitForProxy(engine: ProxyLoadingEngine) =
    createClientPlugin("ProxyLoading") {
        on(SetupRequestContext) { _, proceed ->
            val hold = Job(client.coroutineContext.job)
            try {
                withContext(engine.dispatcher) {
                    engine.awaitLoaded()
                    proceed()
                }
            } finally {
                hold.complete()
            }
        }
    }

// Sends requests through the saved proxy once it has loaded. Only the first request waits out the
// timeout: the others queue behind it and share the engine it builds.
private class ProxyLoadingEngine(
    private val proxyConfigFlow: StateFlow<ProxyConfig?>,
    private val maxRequests: Int?,
    private val maxRequestsPerHost: Int?,
    private val trustUserCertificates: Boolean,
) : HttpClientEngineBase("proxy-loading") {
    override val config = HttpClientEngineConfig()
    override val supportedCapabilities = setOf(HttpTimeoutCapability)

    private val mutex = Mutex()
    private var loadedEngine: HttpClientEngine? = null

    @InternalAPI
    override suspend fun execute(data: HttpRequestData): HttpResponseData = awaitLoaded().execute(data)

    suspend fun awaitLoaded(): HttpClientEngine =
        mutex.withLock {
            loadedEngine
                ?: createPlatformHttpClient(
                    proxyConfig = proxyConfigFlow.awaitLoaded(),
                    maxRequests = maxRequests,
                    maxRequestsPerHost = maxRequestsPerHost,
                    trustUserCertificates = trustUserCertificates,
                ).engine.also { loadedEngine = it }
        }
}
