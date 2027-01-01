package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.model.account.TokenValidation
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.HostTokenRepository
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class ProxyBoundHttpClientTest {
    @Test
    fun toggling_none_to_socks_and_back_to_none_rebuilds_three_times() =
        runBlocking {
            val flow = MutableStateFlow<ProxyConfig>(ProxyConfig.None)
            val built = Collections.synchronizedList(mutableListOf<ProxyConfig>())
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val bound =
                ProxyBoundHttpClient(
                    proxyConfigFlow = flow,
                    externalScope = scope,
                ) { cfg ->
                    built += cfg
                    mockClient()
                }
            try {
                val first = bound.client
                flow.value = ProxyConfig.Socks("127.0.0.1", 1080)
                withTimeout(3_000) { while (bound.client === first) delay(5) }
                val second = bound.client

                flow.value = ProxyConfig.None
                withTimeout(3_000) { while (bound.client === second) delay(5) }
                val third = bound.client

                assertNotSame(first, second)
                assertNotSame(second, third)
                assertEquals(
                    listOf(ProxyConfig.None, ProxyConfig.Socks("127.0.0.1", 1080), ProxyConfig.None),
                    built.toList(),
                )
            } finally {
                bound.close()
                assertTrue(scope.isActive, "close() must never cancel an externally supplied CoroutineScope")
                scope.cancel()
            }
        }

    @Test
    fun slow_retire_does_not_block_subsequent_proxy_switches() =
        runBlocking {
            val flow = MutableStateFlow<ProxyConfig>(ProxyConfig.None)
            val retireGate = CompletableDeferred<Unit>()
            val retiredCount = AtomicInteger(0)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val bound =
                ProxyBoundHttpClient(
                    proxyConfigFlow = flow,
                    externalScope = scope,
                    retire = { old ->
                        retireGate.await()
                        old.close()
                        retiredCount.incrementAndGet()
                    },
                ) { _ -> mockClient() }
            try {
                val c1 = bound.client
                flow.value = ProxyConfig.Socks("127.0.0.1", 1080)
                withTimeout(2_000) { while (bound.client === c1) delay(5) }
                val c2 = bound.client

                flow.value = ProxyConfig.Http("127.0.0.1", 8080)
                withTimeout(2_000) { while (bound.client === c2) delay(5) }
                val c3 = bound.client

                assertNotSame(c2, c3)
                assertEquals(0, retiredCount.get(), "Retire should still be waiting while swap already completed")

                retireGate.complete(Unit)
                withTimeout(2_000) { while (retiredCount.get() < 2) delay(5) }
            } finally {
                bound.close()
                scope.cancel()
            }
        }

    @Test
    fun closing_during_concurrent_build_discards_and_closes_replacement_without_leak() =
        runBlocking {
            val flow = MutableStateFlow<ProxyConfig>(ProxyConfig.None)
            val buildStarted = CountDownLatch(1)
            val allowFinishBuild = CountDownLatch(1)
            val builtClients = Collections.synchronizedList(mutableListOf<HttpClient>())
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val bound =
                ProxyBoundHttpClient(
                    proxyConfigFlow = flow,
                    externalScope = scope,
                ) { cfg ->
                    if (cfg is ProxyConfig.Socks) {
                        buildStarted.countDown()
                        allowFinishBuild.await(5, TimeUnit.SECONDS)
                    }
                    mockClient().also { builtClients += it }
                }
            try {
                flow.value = ProxyConfig.Socks("127.0.0.1", 1080)
                assertTrue(buildStarted.await(3, TimeUnit.SECONDS))

                bound.close()
                allowFinishBuild.countDown()

                withTimeout(3_000) {
                    while (builtClients.size < 2 || builtClients[1].isActive) {
                        delay(5)
                    }
                }
                assertFalse(builtClients[0].isActive, "Initial client must be closed")
                assertFalse(builtClients[1].isActive, "In-flight replacement built after close() must be closed")
                assertTrue(scope.isActive, "External scope must remain active after close()")
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun lazy_mode_defers_client_construction_until_first_access() =
        runBlocking {
            val flow = MutableStateFlow<ProxyConfig>(ProxyConfig.None)
            val buildCount = AtomicInteger(0)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val bound =
                ProxyBoundHttpClient(
                    proxyConfigFlow = flow,
                    externalScope = scope,
                    lazy = true,
                ) { _ ->
                    buildCount.incrementAndGet()
                    mockClient()
                }
            try {
                flow.value = ProxyConfig.Socks("127.0.0.1", 1080)
                delay(50)
                assertEquals(0, buildCount.get(), "Lazy holder must not build a client before first access")

                val created = bound.client
                assertTrue(created.isActive)
                assertEquals(1, buildCount.get())
            } finally {
                bound.close()
                scope.cancel()
            }
        }

    @Test
    fun forgejo_registry_rebuilds_when_switching_back_to_initial_config() =
        runBlocking {
            val flow = MutableStateFlow<ProxyConfig>(ProxyConfig.None)
            val seenConfigs = Collections.synchronizedList(mutableListOf<ProxyConfig>())
            val registry =
                ForgejoClientRegistry(
                    proxyConfigFlow = flow,
                    hostTokenRepository = EmptyHostTokenRepository,
                ) { host, cfg ->
                    seenConfigs += cfg
                    ForgejoApiClient(
                        host = host,
                        proxyConfig = cfg,
                        hostTokenRepository = EmptyHostTokenRepository,
                    )
                }
            try {
                val c1 = registry.clientFor("codeberg.org")
                flow.value = ProxyConfig.Socks("127.0.0.1", 1080)
                withTimeout(3_000) { while (registry.clientFor("codeberg.org") === c1) delay(5) }
                val c2 = registry.clientFor("codeberg.org")

                flow.value = ProxyConfig.None
                withTimeout(3_000) { while (registry.clientFor("codeberg.org") === c2) delay(5) }

                assertEquals(
                    listOf(ProxyConfig.None, ProxyConfig.Socks("127.0.0.1", 1080), ProxyConfig.None),
                    seenConfigs.toList(),
                )
            } finally {
                registry.close()
            }
        }

    @Test
    fun forgejo_registry_uses_a_changed_proxy_for_the_very_next_client() =
        runBlocking {
            val proxy = ProxyConfig.Socks("127.0.0.1", 1080)
            val flow = MutableStateFlow<ProxyConfig>(ProxyConfig.None)
            val configs = ConcurrentHashMap<ForgejoApiClient, ProxyConfig>()
            val registry =
                ForgejoClientRegistry(
                    proxyConfigFlow = flow,
                    hostTokenRepository = EmptyHostTokenRepository,
                ) { host, cfg ->
                    ForgejoApiClient(
                        host = host,
                        proxyConfig = cfg,
                        hostTokenRepository = EmptyHostTokenRepository,
                    ).also { configs[it] = cfg }
                }
            try {
                registry.clientFor("codeberg.org")
                flow.value = proxy
                assertEquals(proxy, configs[registry.clientFor("codeberg.org")])

                flow.value = ProxyConfig.None
                assertEquals(ProxyConfig.None, configs[registry.clientFor("git.example.org")])
                assertEquals(ProxyConfig.None, configs[registry.clientFor("codeberg.org")])
            } finally {
                registry.close()
            }
        }

    private fun mockClient(): HttpClient = HttpClient(MockEngine { respondOk("ok") })

    private object EmptyHostTokenRepository : HostTokenRepository {
        override fun observeAll() = MutableStateFlow(emptyList<HostToken>())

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
}
