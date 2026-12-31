package zed.rainxch.githubstore.app

import coil3.PlatformContext
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.di.coreModule
import zed.rainxch.core.data.di.networkModule
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.ConnectivityJudge
import zed.rainxch.core.data.scheduling.DesktopMonotonicClock
import zed.rainxch.core.data.scheduling.MonotonicClock
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorStatus
import zed.rainxch.core.domain.model.mirror.MirrorType
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.network.MirrorLatencyProbe
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.HiddenReposRepository
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.SeenReposRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.feed.data.di.feedModule
import zed.rainxch.feed.domain.repository.FeedRepository
import zed.rainxch.githubstore.app.images.appImageLoader
import zed.rainxch.home.data.data_source.CachedRepositoriesDataSource
import zed.rainxch.home.data.di.homeModule
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains

class ProxyCoverageTest {
    private val koin =
        koinApplication(createEagerInstances = false) {
            modules(
                coreModule,
                networkModule,
                homeModule,
                feedModule,
                module {
                    single<KomiStoreLogger> { stub() }
                    single<TokenStore> { stub() }
                    single<HostTokenRepository> { stub() }
                    single<MonotonicClock> { DesktopMonotonicClock() }
                    single<DiagnosticReporter> { NoOpDiagnosticReporter }
                    single<ConnectivityJudge> { ConnectivityJudge { ConnectivityJudge.Verdict.Online } }
                    single { CacheManager(cacheDao = stub()) }
                    single<InstalledAppsRepository> { stub() }
                    single<FavouritesRepository> { stub() }
                    single<StarredRepository> { stub() }
                    single<SeenReposRepository> { stub() }
                    single<HiddenReposRepository> { stub() }
                    // Nothing listens on port 1, so the feeds fall back to the raw GitHub mirror.
                    single { BackendApiClient(MutableStateFlow(ProxyConfig.Http("127.0.0.1", 1)), tokenStore = stub()) }
                },
            )
        }.koin

    @AfterTest
    fun tearDown() {
        ProxyManager.setConfig(ProxyScope.DISCOVERY, ProxyConfig.System)
        koin.close()
    }

    @Test
    fun the_shared_plain_client_follows_the_proxy() =
        assertFollowsProxy("GET http://readme.test/image.png HTTP/1.1") {
            koin.get<HttpClient>(named("test")).get("http://readme.test/image.png")
        }

    @Test
    fun images_follow_the_proxy() {
        val context = PlatformContext.INSTANCE
        val loader = appImageLoader(context) { koin.get(named("test")) }
        // Coil caches the 404 on disk, which would answer the second request.
        val request =
            ImageRequest
                .Builder(context)
                .data("http://images.test/icon.png")
                .diskCachePolicy(CachePolicy.DISABLED)
                .build()
        assertFollowsProxy("GET http://images.test/icon.png HTTP/1.1") {
            loader.execute(request)
        }
    }

    @Test
    fun mirror_latency_probes_follow_the_proxy() {
        val mirror =
            MirrorConfig(
                id = "mirror",
                name = "Mirror",
                urlTemplate = "https://mirror.test/{url}",
                type = MirrorType.COMMUNITY,
                status = MirrorStatus.UNKNOWN,
                latencyMs = null,
                lastCheckedAt = null,
            )
        assertFollowsProxy("CONNECT mirror.test:443 HTTP/1.1") {
            koin.get<MirrorLatencyProbe>().probe(listOf(mirror))
        }
    }

    @Test
    fun the_home_fallback_follows_the_proxy() =
        assertFollowsProxy(RAW_GITHUB) {
            koin.get<CachedRepositoriesDataSource>().getCachedTrendingRepos(DiscoveryPlatform.Windows, forceRefresh = true)
        }

    @Test
    fun the_feed_fallback_follows_the_proxy() =
        assertFollowsProxy(RAW_GITHUB) {
            koin.get<FeedRepository>().getFeed(DiscoveryPlatform.Windows, page = 1, forceRefresh = true)
        }

    private fun assertFollowsProxy(
        requestLine: String,
        request: suspend () -> Unit,
    ) = runBlocking {
        repeat(2) {
            FakeProxy().use { proxy ->
                koin.get<NetworkGateway>().resetSoftState()
                ProxyManager.setConfig(ProxyScope.DISCOVERY, proxy.config)
                request()
                assertContains(proxy.requestLines, requestLine)
            }
        }
    }

    // Every call on the returned object does nothing and returns a safe empty value.
    private inline fun <reified T : Any> stub(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            when (method.returnType) {
                Flow::class.java -> emptyFlow<Any>()
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                else -> null
            }
        } as T

    // Answers every request with 404, so nothing leaves the machine.
    private class FakeProxy : AutoCloseable {
        private val server = ServerSocket(0, 0, InetAddress.getLoopbackAddress())

        val config = ProxyConfig.Http(host = "127.0.0.1", port = server.localPort)
        val requestLines: MutableList<String> = Collections.synchronizedList(mutableListOf())

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    try {
                        server.accept().use { socket ->
                            val input = socket.getInputStream().bufferedReader()
                            requestLines += input.readLine().orEmpty()
                            val _ = input.lineSequence().takeWhile { it.isNotEmpty() }.count()
                            socket.getOutputStream().write(NOT_FOUND.toByteArray())
                        }
                    } catch (_: IOException) {
                        continue
                    }
                }
            }
        }

        override fun close() = server.close()
    }

    private companion object {
        const val RAW_GITHUB = "CONNECT raw.githubusercontent.com:443 HTTP/1.1"
        const val NOT_FOUND = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    }
}
