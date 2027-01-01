package zed.rainxch.core.data.network

import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.repository.RateLimitRepositoryImpl
import zed.rainxch.core.data.services.DesktopDownloader
import zed.rainxch.core.data.services.FakeFileLocations
import zed.rainxch.core.data.services.FakeTokenStore
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.TokenValidation
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame

class LateProxyConfigTest {
    private val startupProxy = FakeProxy()
    private val savedProxy = FakeProxy()
    private val config = LateProxyConfig(startup = startupProxy.config, saved = savedProxy.config)
    private val loading = MutableStateFlow<ProxyConfig?>(null)
    private val systemProxies = ProxySelector.getDefault()

    @AfterTest
    fun tearDown() {
        ProxySelector.setDefault(systemProxies)
        startupProxy.close()
        savedProxy.close()
    }

    @Test
    fun the_backend_client_moves_to_a_proxy_that_loads_before_it_listens() =
        runBlocking {
            val api = BackendApiClient(config, FakeTokenStore())

            config.loadSaved()
            api.getCategory(category = "trending", platform = "android")

            assertOnlySavedProxyGot("CONNECT api.github-store.org:443 HTTP/1.1")
            api.close()
        }

    @Test
    fun the_github_client_moves_to_a_proxy_that_loads_before_it_listens() =
        runBlocking {
            val provider = gitHubClientProvider(config)

            config.loadSaved()
            provider.client.get("http://github.test/")

            assertOnlySavedProxyGot("GET http://github.test/ HTTP/1.1")
            provider.close()
        }

    @Test
    fun the_translation_client_moves_to_a_proxy_that_loads_before_it_listens() =
        runBlocking {
            val provider = TranslationClientProvider(config)

            config.loadSaved()
            provider.client.get("http://translate.test/")

            assertOnlySavedProxyGot("GET http://translate.test/ HTTP/1.1")
            provider.close()
        }

    @Test
    fun a_forge_client_built_before_the_proxy_loads_is_replaced() =
        runBlocking {
            val registry = ForgejoClientRegistry(config, FakeHostTokenRepository())
            val beforeLoad = registry.clientFor("codeberg.org")

            config.loadSaved()

            assertNotSame(beforeLoad, registry.clientFor("codeberg.org"))
            registry.close()
        }

    @Test
    fun the_backend_client_holds_requests_until_the_proxy_loads() {
        val api = BackendApiClient(loading, FakeTokenStore())

        assertHeldUntilLoaded("CONNECT api.github-store.org:443 HTTP/1.1") {
            api.getCategory(category = "trending", platform = "android")
        }
        api.close()
    }

    @Test
    fun the_github_client_holds_requests_until_the_proxy_loads() {
        val provider = gitHubClientProvider(loading)

        assertHeldUntilLoaded("GET http://github.test/ HTTP/1.1") {
            assertEquals(HttpStatusCode.NotFound, provider.client.get("http://github.test/").status)
        }
        provider.close()
    }

    @Test
    fun the_translation_client_holds_requests_until_the_proxy_loads() {
        val provider = TranslationClientProvider(loading)

        assertHeldUntilLoaded("GET http://translate.test/ HTTP/1.1") {
            provider.client.get("http://translate.test/")
        }
        provider.close()
    }

    @Test
    fun the_image_client_holds_requests_until_the_proxy_loads() {
        val provider = DiscoveryClientProvider(loading)

        assertHeldUntilLoaded("GET http://images.test/ HTTP/1.1") {
            provider.client.get("http://images.test/")
        }
    }

    @Test
    fun a_forge_client_holds_requests_until_the_proxy_loads() {
        val registry = ForgejoClientRegistry(loading, FakeHostTokenRepository())

        assertHeldUntilLoaded("CONNECT codeberg.org:443 HTTP/1.1") {
            // Stops before the client's own retries, which take several seconds.
            withTimeoutOrNull(1_500) { registry.clientFor("codeberg.org").getRepository("owner", "repo") }
        }
        runBlocking { registry.close() }
    }

    @Test
    fun downloads_wait_until_the_proxy_loads() {
        val dir = Files.createTempDirectory("komi-late-proxy").toFile()
        val downloader =
            DesktopDownloader(
                files = FakeFileLocations(dir),
                tokenStore = FakeTokenStore(),
                digestVerifier = StreamDigestVerifier,
                proxyConfigFlow = loading,
            )

        assertHeldUntilLoaded("GET http://files.test/app.exe HTTP/1.1") {
            downloader
                .download(url = "http://files.test/app.exe", suggestedFileName = "app.exe", bypassMirror = true, identity = null)
                .catch { }
                .collect()
        }
        dir.deleteRecursively()
    }

    @Test
    fun requests_go_out_directly_when_the_proxy_does_not_load_in_five_seconds() =
        runBlocking {
            sendDirectRequestsTo(startupProxy)
            // Its requests time out after five seconds of their own, which the wait must not use up.
            val api = BackendApiClient(loading, FakeTokenStore())

            val sending = launch(Dispatchers.Default) { repeat(2) { api.getCategory("trending", "android") } }
            delay(4_500)
            assertEquals(emptyList(), startupProxy.requestLines.toList())

            // Too short for the second request to wait five seconds of its own.
            withTimeout(4_500) { sending.join() }
            assertEquals(List(2) { "CONNECT api.github-store.org:443 HTTP/1.1" }, startupProxy.requestLines.toList())
            api.close()
        }

    @Test
    fun requests_do_not_wait_out_the_limit_when_no_proxy_is_saved() =
        runBlocking {
            sendDirectRequestsTo(startupProxy)
            val provider = gitHubClientProvider(loading)

            val sending = launch(Dispatchers.Default) { provider.client.get("http://github.test/") }
            delay(300)
            loading.value = ProxyConfig.System

            withTimeout(1_500) { sending.join() }
            assertEquals(1, startupProxy.requestLines.size)
            provider.close()
        }

    @Test
    fun the_wait_does_not_use_up_a_requests_own_timeout() =
        runBlocking {
            val provider = DiscoveryClientProvider(loading)
            val response =
                async(Dispatchers.Default) {
                    provider.client.get("http://images.test/") { timeout { requestTimeoutMillis = 1_000 } }
                }

            delay(1_500)
            loading.value = savedProxy.config

            assertEquals(HttpStatusCode.NotFound, withTimeout(5_000) { response.await() }.status)
        }

    @Test
    fun a_waiting_request_survives_its_client_being_closed() =
        runBlocking {
            val client = DiscoveryClientProvider(loading).client
            val response = async(Dispatchers.Default) { client.get("http://images.test/") }

            delay(300)
            client.close()
            loading.value = savedProxy.config

            assertEquals(HttpStatusCode.NotFound, withTimeout(5_000) { response.await() }.status)
        }

    @Test
    fun a_waiting_request_still_times_out_after_its_client_is_closed() =
        runBlocking {
            ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { silentProxy ->
                val client = DiscoveryClientProvider(loading).client
                val sending =
                    launch(Dispatchers.Default) {
                        assertFailsWith<HttpRequestTimeoutException> {
                            client.get("http://images.test/") { timeout { requestTimeoutMillis = 500 } }
                        }
                    }

                delay(300)
                client.close()
                loading.value = ProxyConfig.Http(host = "127.0.0.1", port = silentProxy.localPort)

                withTimeout(5_000) { sending.join() }
            }
        }

    @Test
    fun a_waiting_request_goes_out_while_its_callers_thread_is_busy() =
        runBlocking {
            val callerThread = Executors.newSingleThreadExecutor()
            val provider = DiscoveryClientProvider(loading)
            val sending = launch(callerThread.asCoroutineDispatcher()) { provider.client.get("http://images.test/") }

            delay(300)
            val busy = CountDownLatch(1)
            callerThread.execute { busy.await() }
            loading.value = savedProxy.config

            try {
                withTimeout(3_000) { while (savedProxy.requestLines.isEmpty()) delay(10) }
            } finally {
                busy.countDown()
            }
            sending.join()
            callerThread.shutdown()
        }

    private fun assertHeldUntilLoaded(
        requestLine: String,
        request: suspend () -> Unit,
    ) = runBlocking {
        sendDirectRequestsTo(startupProxy)
        val sending = launch(Dispatchers.Default) { request() }
        delay(300)
        assertEquals(emptyList(), startupProxy.requestLines.toList())

        loading.value = savedProxy.config

        withTimeout(5_000) { sending.join() }
        assertOnlySavedProxyGot(requestLine)
    }

    // "System" on desktop asks the default selector, so a request that skips the hold shows up here.
    private fun sendDirectRequestsTo(proxy: FakeProxy) {
        val address = Proxy(Proxy.Type.HTTP, InetSocketAddress(proxy.config.host, proxy.config.port))
        ProxySelector.setDefault(
            object : ProxySelector() {
                override fun select(uri: URI?): List<Proxy> = listOf(address)

                override fun connectFailed(
                    uri: URI?,
                    address: SocketAddress?,
                    failure: IOException?,
                ) = Unit
            },
        )
    }

    private fun gitHubClientProvider(proxyConfigFlow: StateFlow<ProxyConfig?>) =
        GitHubClientProvider(
            tokenStore = FakeTokenStore(),
            rateLimitRepository = RateLimitRepositoryImpl(),
            userSessionRepository = FakeUserSessionRepository(),
            hostTokenRepository = FakeHostTokenRepository(),
            proxyConfigFlow = proxyConfigFlow,
        )

    private fun assertOnlySavedProxyGot(requestLine: String) {
        assertEquals(emptySet(), startupProxy.requestLines.toSet())
        assertEquals(setOf(requestLine), savedProxy.requestLines.toSet())
    }

    // Holds collectors back until the saved config has replaced the startup one, as a slow
    // dispatcher can do at startup: the first value they get is already the saved one.
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class LateProxyConfig(
        startup: ProxyConfig,
        private val saved: ProxyConfig,
    ) : StateFlow<ProxyConfig> {
        private val load = CompletableDeferred<Unit>()
        private val handled = CompletableDeferred<Unit>()

        @Volatile
        override var value: ProxyConfig = startup
            private set

        override val replayCache: List<ProxyConfig> get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<ProxyConfig>): Nothing {
            load.await()
            collector.emit(value)
            handled.complete(Unit)
            awaitCancellation()
        }

        suspend fun loadSaved() {
            value = saved
            load.complete(Unit)
            withTimeout(5_000) { handled.await() }
        }
    }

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

    private class FakeUserSessionRepository : UserSessionRepository {
        override fun isUserLoggedIn(): Flow<Boolean> = flowOf(false)

        override fun getUser(): Flow<UserProfile?> = flowOf(null)

        override suspend fun isCurrentlyUserLoggedIn(): Boolean = false

        override val lastKnownSession: SessionSnapshot? = null

        override suspend fun primeSession() = Unit

        override fun clearLastKnownSession() = Unit

        override val sessionExpiredEvent: SharedFlow<Unit> = MutableSharedFlow()

        override suspend fun notifySessionExpired(tokenKey: String?) = Unit

        override suspend fun notifyRequestSucceeded(tokenKey: String?) = Unit

        override suspend fun logout() = Unit
    }

    private class FakeHostTokenRepository : HostTokenRepository {
        override fun observeAll(): Flow<List<HostToken>> = emptyFlow()

        override suspend fun get(host: String): HostToken? = null

        override suspend fun set(
            host: String,
            token: String,
            displayName: String?,
        ) = Unit

        override suspend fun delete(host: String) = Unit

        override suspend fun validate(
            host: String,
            token: String,
        ): Result<TokenValidation> = Result.failure(UnsupportedOperationException())
    }

    private companion object {
        const val NOT_FOUND = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    }
}
