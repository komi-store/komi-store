package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.scheduling.FakeHostTokenRepository
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.domain.model.settings.ProxyConfig
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class BackendAndForgejoClientLifecycleTest {
    @Test
    fun backend_proxy_change_builds_a_replacement_and_swaps_it_in() =
        runBlocking {
            val flow = MutableStateFlow<ProxyConfig>(ProxyConfig.None)
            val builds = AtomicInteger(0)
            val backend =
                BackendApiClient(
                    proxyConfigFlow = flow,
                    tokenStore = FakeTokenStore(),
                    clientFactory = {
                        builds.incrementAndGet()
                        HttpClient(
                            MockEngine {
                                respond("{}", HttpStatusCode.OK)
                            },
                        )
                    },
                )
            try {
                assertEquals(1, builds.get())
                flow.value = ProxyConfig.Http(host = "127.0.0.1", port = 8080)
                withTimeout(5_000L) {
                    while (builds.get() < 2) delay(10L)
                }

                assertEquals(2, builds.get(), "the replacement must be built exactly once")
            } finally {
                backend.close()
            }
        }

    @Test
    fun forgejo_proxy_change_rebuilds_each_existing_host_atomically() =
        runBlocking {
            val flow = MutableStateFlow<ProxyConfig>(ProxyConfig.None)
            val calls = CopyOnWriteArrayList<Pair<String, ProxyConfig>>()
            val registry =
                ForgejoClientRegistry(
                    proxyConfigFlow = flow,
                    hostTokenRepository = FakeHostTokenRepository(),
                    clientFactory = { host, config ->
                        calls += host to config
                        ForgejoApiClient(
                            host = host,
                            proxyConfig = config,
                            hostTokenRepository = FakeHostTokenRepository(),
                        )
                    },
                )
            try {
                val first = registry.clientFor("Example.COM")
                assertEquals(1, calls.size)
                assertEquals("example.com", calls.single().first)
                assertTrue(calls.single().second == ProxyConfig.None)

                flow.value = ProxyConfig.Http(host = "127.0.0.1", port = 8080)
                withTimeout(5_000L) {
                    while (calls.size < 2) delay(10L)
                }

                assertEquals(2, calls.size)
                assertEquals("example.com", calls[1].first)
                assertTrue(calls[1].second == ProxyConfig.Http(host = "127.0.0.1", port = 8080))
                val second = registry.clientFor("example.com")
                assertNotSame(first, second, "the host must resolve to the replacement client")
                assertEquals(2, calls.size, "an existing host must not be rebuilt twice")
            } finally {
                registry.close()
            }
        }
}
