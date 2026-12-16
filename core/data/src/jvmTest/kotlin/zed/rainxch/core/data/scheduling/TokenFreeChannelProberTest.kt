package zed.rainxch.core.data.scheduling

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.model.settings.ProxyConfig
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TokenFreeChannelProberTest {
    @Test
    fun headProbeUsesHeadOnlySharedUserAgentAndTreatsNon2xxAsReachable() =
        runBlocking {
            val requests = CopyOnWriteArrayList<String>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val client =
                HttpClient(
                    MockEngine { request ->
                        requests +=
                            listOf(
                                request.method.value,
                                request.url.protocol.name,
                                request.url.host,
                                request.url.encodedPath,
                                "ua=${request.headers[HttpHeaders.UserAgent]}",
                                "auth=${request.headers[HttpHeaders.Authorization]}",
                            ).joinToString("|")
                        respond("", HttpStatusCode.NotImplemented)
                    },
                ) { configureTokenFreeProbe() }
            val prober =
                TokenFreeChannelProber(
                    proxyConfigFlow = MutableStateFlow<ProxyConfig>(ProxyConfig.System),
                    appScope = scope,
                    clientFactory = { client },
                )
            try {
                assertTrue(prober.probe("probe.example.invalid"))
                assertEquals(
                    listOf(
                        "HEAD|https|probe.example.invalid|/|ua=GithubStore/1.0 (KMP)|auth=null",
                    ),
                    requests.toList(),
                )
            } finally {
                scope.cancel()
                prober.close()
            }
        }

    @Test
    fun redirectsAreNotFollowedAndStillCountAsReachable() =
        runBlocking {
            val requestedUrls = CopyOnWriteArrayList<String>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val client =
                HttpClient(
                    MockEngine { request ->
                        requestedUrls += "${request.url.host}${request.url.encodedPath}"
                        if (request.url.host == "probe.example.invalid") {
                            respond(
                                content = "",
                                status = HttpStatusCode.Found,
                                headers = headersOf(HttpHeaders.Location, "https://elsewhere.invalid/"),
                            )
                        } else {
                            respond("", HttpStatusCode.OK)
                        }
                    },
                ) { configureTokenFreeProbe() }
            val prober =
                TokenFreeChannelProber(
                    proxyConfigFlow = MutableStateFlow<ProxyConfig>(ProxyConfig.None),
                    appScope = scope,
                    clientFactory = { client },
                )
            try {
                assertTrue(prober.probe("probe.example.invalid"))
                assertEquals(listOf("probe.example.invalid/"), requestedUrls.toList())
            } finally {
                scope.cancel()
                prober.close()
            }
        }

    @Test
    fun transportFailureReturnsFalse() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val client =
                HttpClient(
                    MockEngine { throw IOException("unreachable") },
                ) { configureTokenFreeProbe() }
            val prober =
                TokenFreeChannelProber(
                    proxyConfigFlow = MutableStateFlow<ProxyConfig>(ProxyConfig.None),
                    appScope = scope,
                    clientFactory = { client },
                )
            try {
                assertFalse(prober.probe("probe.example.invalid"))
            } finally {
                scope.cancel()
                prober.close()
            }
        }

    @Test
    fun proxyConfigChangeRebuildsProbeClient() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val configFlow = MutableStateFlow<ProxyConfig>(ProxyConfig.None)
            val probedUrls = CopyOnWriteArrayList<String>()
            val nextClientIndex = AtomicInteger(0)
            val prober =
                TokenFreeChannelProber(
                    proxyConfigFlow = configFlow,
                    appScope = scope,
                    clientFactory = { _ ->
                        val clientIndex = nextClientIndex.getAndIncrement()
                        HttpClient(
                            MockEngine { request ->
                                probedUrls += "client-$clientIndex:${request.url.host}"
                                respond("", HttpStatusCode.OK)
                            },
                        ) { configureTokenFreeProbe() }
                    },
                )
            try {
                assertEquals(0, nextClientIndex.get(), "no probe client should exist before the first probe")
                assertTrue(prober.probe("first.example.invalid"))
                assertEquals(listOf("client-0:first.example.invalid"), probedUrls.toList())

                configFlow.value = ProxyConfig.Http(host = "127.0.0.1", port = 8080)
                withTimeout(5_000) {
                    while (probedUrls.none { it.startsWith("client-1:") }) {
                        prober.probe("second.example.invalid")
                        delay(5)
                    }
                }
                assertEquals(2, nextClientIndex.get())
                assertEquals("client-1:second.example.invalid", probedUrls.last())
            } finally {
                scope.cancel()
                prober.close()
            }
        }

    @Test
    fun clientReplacementCancellationRetriesOnReplacementInsteadOfReportingFailure() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val configFlow = MutableStateFlow<ProxyConfig>(ProxyConfig.None)
            val firstRequestStarted = CompletableDeferred<Unit>()
            val nextClientIndex = AtomicInteger(0)
            val prober =
                TokenFreeChannelProber(
                    proxyConfigFlow = configFlow,
                    appScope = scope,
                    clientFactory = { _ ->
                        val clientIndex = nextClientIndex.getAndIncrement()
                        HttpClient(
                            MockEngine {
                                if (clientIndex == 0) {
                                    firstRequestStarted.complete(Unit)
                                    awaitCancellation()
                                } else {
                                    respond("", HttpStatusCode.OK)
                                }
                            },
                        ) { configureTokenFreeProbe() }
                    },
                )
            try {
                val result = async { prober.probe("probe.example.invalid") }
                withTimeout(5_000) { firstRequestStarted.await() }
                configFlow.value = ProxyConfig.Http(host = "127.0.0.1", port = 8080)
                assertTrue(withTimeout(5_000) { result.await() })
                assertEquals(2, nextClientIndex.get())
            } finally {
                scope.cancel()
                prober.close()
            }
        }
}
