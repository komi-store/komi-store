package zed.rainxch.core.data.network

import io.ktor.client.request.get
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.repository.RateLimitRepositoryImpl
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
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame

class LateProxyConfigTest {
    private val startupProxy = FakeProxy()
    private val savedProxy = FakeProxy()
    private val config = LateProxyConfig(startup = startupProxy.config, saved = savedProxy.config)

    @AfterTest
    fun tearDown() {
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
            val provider =
                GitHubClientProvider(
                    tokenStore = FakeTokenStore(),
                    rateLimitRepository = RateLimitRepositoryImpl(),
                    userSessionRepository = FakeUserSessionRepository(),
                    hostTokenRepository = FakeHostTokenRepository(),
                    proxyConfigFlow = config,
                )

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
                            input.lineSequence().takeWhile { it.isNotEmpty() }.count()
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
