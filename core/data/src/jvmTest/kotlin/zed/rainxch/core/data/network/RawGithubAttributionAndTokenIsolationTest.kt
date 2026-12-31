package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.utils.io.writeStringUtf8
import io.ktor.utils.io.writer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.mirror.BundledMirrors
import zed.rainxch.core.data.mirror.RoutePlanSnapshot
import zed.rainxch.core.data.scheduling.ChannelGate
import zed.rainxch.core.data.scheduling.FakeMonotonicClock
import zed.rainxch.core.data.scheduling.FakeRateLimitRepository
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.scheduling.createInMemoryNetworkGateway
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.MirrorStatus
import zed.rainxch.core.domain.model.mirror.MirrorType
import zed.rainxch.core.domain.model.mirror.TrafficKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RawGithubAttributionAndTokenIsolationTest {
    @Test
    fun a_route_that_never_answers_hands_over_to_the_next_one() =
        runBlocking {
            val saved = ProxyManager.captureTestSnapshot()
            val visitedHosts = mutableListOf<String>()
            val client =
                HttpClient(
                    MockEngine { req ->
                        visitedHosts += req.url.host
                        if (req.url.host == "silent.example") awaitCancellation()
                        respond("# README", HttpStatusCode.OK)
                    },
                )
            try {
                ProxyManager.setRoutePlan(
                    RoutePlanSnapshot(
                        preference = MirrorPreference.PinnedSingle("silent"),
                        catalog = listOf(BundledMirrors.ALL.first { it.id == MirrorConfig.DIRECT_ID }, silentMirror),
                    ),
                )
                assertEquals("# README", readme(client))
                assertEquals(listOf("silent.example", "raw.githubusercontent.com"), visitedHosts)
            } finally {
                client.close()
                ProxyManager.restoreTestSnapshot(saved)
            }
        }

    @Test
    fun only_the_wait_for_the_answer_is_limited_not_the_whole_file() =
        runBlocking {
            val saved = ProxyManager.captureTestSnapshot()
            val body =
                writer(Dispatchers.IO) {
                    delay(600L)
                    channel.writeStringUtf8("# README")
                }.channel
            val client = HttpClient(MockEngine { respond(body, HttpStatusCode.OK) })
            try {
                ProxyManager.setRoutePlan(RoutePlanSnapshot(preference = MirrorPreference.DirectOnly))
                assertEquals("# README", readme(client, answerTimeoutMs = 300L))
            } finally {
                client.close()
                ProxyManager.restoreTestSnapshot(saved)
            }
        }

    private val silentMirror =
        MirrorConfig(
            id = "silent",
            name = "Silent Mirror",
            urlTemplate = "https://silent.example/{url}",
            type = MirrorType.COMMUNITY,
            status = MirrorStatus.OK,
            latencyMs = null,
            lastCheckedAt = null,
        )

    private suspend fun readme(
        client: HttpClient,
        answerTimeoutMs: Long = 10_000L,
    ): String? =
        GatewayNetworkRunner(createInMemoryNetworkGateway(FakeMonotonicClock(initialMonotonicMs = 1_000L))).runRawGithubHttp(
            rawUrl = "https://raw.githubusercontent.com/acme/repo/main/README.md",
            sourcePrefix = "raw",
            owner = "Test",
            operationId = "raw-answer-wait",
            source = NetworkSource.Details,
            finalHopTimeoutMs = answerTimeoutMs,
            request = { targetUrl -> client.prepareGet(targetUrl) },
            decode = { resp -> if (resp.status.isSuccess()) resp.bodyAsText() else null },
        )

    @Test
    @Suppress("LongMethod")
    fun mirror_502_suspends_mirror_host_only_while_raw_github_stays_healthy_and_auth_headers_never_leak() =
        runBlocking {
            val saved = ProxyManager.captureTestSnapshot()
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway = createInMemoryNetworkGateway(clock)
            val catalog =
                listOf(
                    BundledMirrors.ALL.first { it.id == MirrorConfig.DIRECT_ID },
                    MirrorConfig(
                        id = "bad_mirror",
                        name = "Bad Mirror",
                        urlTemplate = "https://bad-mirror.example/{url}",
                        type = MirrorType.COMMUNITY,
                        status = MirrorStatus.OK,
                        latencyMs = 5,
                        lastCheckedAt = null,
                    ),
                )
            val seenAuthByHost = mutableMapOf<String, MutableList<String?>>()
            val seenApiVerByHost = mutableMapOf<String, MutableList<String?>>()
            val mockEngine =
                MockEngine { req ->
                    val host = req.url.host.lowercase()
                    seenAuthByHost.getOrPut(host) { mutableListOf() } += req.headers[HttpHeaders.Authorization]
                    seenApiVerByHost.getOrPut(host) { mutableListOf() } += req.headers[GITHUB_API_VERSION_HEADER]
                    when (host) {
                        "bad-mirror.example" -> respond("bad gateway", HttpStatusCode.BadGateway)
                        "raw.githubusercontent.com" -> respond("# README", HttpStatusCode.OK)
                        "api.github.com" -> respond("{}", HttpStatusCode.OK)
                        else -> respond("unexpected", HttpStatusCode.InternalServerError)
                    }
                }
            val client =
                createGitHubHttpClientForTesting(
                    baseClient = HttpClient(mockEngine),
                    tokenStore = FakeTokenStore(initialToken = "gho_secret_oauth_token"),
                    rateLimitRepository = FakeRateLimitRepository(),
                )
            try {
                ProxyManager.setRoutePlan(
                    RoutePlanSnapshot(
                        preference = MirrorPreference.AutoPool(setOf("bad_mirror", MirrorConfig.DIRECT_ID)),
                        catalog = catalog,
                        measuredLatencies = mapOf("bad_mirror" to 5, MirrorConfig.DIRECT_ID to 50),
                    ),
                )
                val runner = GatewayNetworkRunner(gateway)

                // Drive enough 502 failures on bad-mirror.example to trip its ChannelGate to Suspended.
                repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) { idx ->
                    ProxyManager.clearAllStickyRoutes()
                    val body =
                        runner.runRawGithubHttp(
                            rawUrl = "https://raw.githubusercontent.com/acme/repo/main/README.md",
                            sourcePrefix = "raw",
                            owner = "Test",
                            operationId = "raw-test-$idx",
                            source = NetworkSource.Details,
                            trafficClass = NetworkTrafficClass.InteractiveUi,
                            request = { targetUrl ->
                                client.prepareGet(targetUrl) {
                                    attributes.put(NO_MIRROR_REWRITE, true)
                                }
                            },
                            decode = { resp -> if (resp.status.isSuccess()) resp.bodyAsText() else null },
                        )
                    assertEquals("# README", body)
                }

                // Official raw.githubusercontent.com must stay healthy while bad-mirror.example is suspended.
                assertEquals(
                    0,
                    gateway.effectiveCapForSource("bad-mirror.example", "bad-mirror.example"),
                    "Repeated mirror 502 must suspend mirror host",
                )
                assertTrue(
                    gateway.effectiveCapForSource("raw.githubusercontent.com", "raw.githubusercontent.com") > 0,
                    "Official raw.githubusercontent.com must remain healthy",
                )

                // Verify official api.github.com still receives Bearer token and API version header.
                client.get("https://api.github.com/repos/acme/repo")

                assertTrue(seenAuthByHost["bad-mirror.example"].orEmpty().isNotEmpty())
                assertTrue(
                    seenAuthByHost["bad-mirror.example"].orEmpty().all { it == null },
                    "Third-party mirror must receive 0 Authorization headers even with NO_MIRROR_REWRITE",
                )
                assertTrue(
                    seenApiVerByHost["bad-mirror.example"].orEmpty().all { it == null },
                    "Third-party mirror must receive 0 X-GitHub-Api-Version headers",
                )
                assertEquals(
                    "Bearer gho_secret_oauth_token",
                    seenAuthByHost["api.github.com"]?.firstOrNull(),
                )
                assertEquals(
                    "Bearer gho_secret_oauth_token",
                    seenAuthByHost["raw.githubusercontent.com"]?.firstOrNull(),
                )
            } finally {
                client.close()
                ProxyManager.restoreTestSnapshot(saved)
            }
        }

    @Test
    @Suppress("LongMethod")
    fun mirror_404_fails_over_to_next_candidate_while_authoritative_direct_404_stops_immediately() =
        runBlocking {
            val saved = ProxyManager.captureTestSnapshot()
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway = createInMemoryNetworkGateway(clock)
            val catalog =
                listOf(
                    BundledMirrors.ALL.first { it.id == MirrorConfig.DIRECT_ID },
                    MirrorConfig(
                        id = "m_stale",
                        name = "Stale Mirror",
                        urlTemplate = "https://stale.example/{url}",
                        type = MirrorType.COMMUNITY,
                        status = MirrorStatus.OK,
                        latencyMs = 10,
                        lastCheckedAt = null,
                    ),
                    MirrorConfig(
                        id = "m_fresh",
                        name = "Fresh Mirror",
                        urlTemplate = "https://fresh.example/{url}",
                        type = MirrorType.COMMUNITY,
                        status = MirrorStatus.OK,
                        latencyMs = 20,
                        lastCheckedAt = null,
                    ),
                )
            val visitedHosts = mutableListOf<String>()
            val mockEngine =
                MockEngine { req ->
                    val host = req.url.host.lowercase()
                    visitedHosts += host
                    when (host) {
                        "stale.example" -> respond("not found", HttpStatusCode.NotFound)
                        "fresh.example" -> respond("fresh content", HttpStatusCode.OK)
                        "raw.githubusercontent.com" -> respond("really missing", HttpStatusCode.NotFound)
                        else -> respond("err", HttpStatusCode.InternalServerError)
                    }
                }
            val client = HttpClient(mockEngine)
            try {
                val runner = GatewayNetworkRunner(gateway)

                // Case 1: Mirror 404 fails over to next candidate (m_fresh) and succeeds.
                ProxyManager.setRoutePlan(
                    RoutePlanSnapshot(
                        preference = MirrorPreference.AutoPool(setOf("m_stale", "m_fresh")),
                        catalog = catalog,
                    ),
                )
                val recovered =
                    runner.runRawGithubHttp(
                        rawUrl = "https://raw.githubusercontent.com/acme/repo/main/README.md",
                        sourcePrefix = "raw",
                        owner = "Test",
                        operationId = "raw-mirror-404",
                        source = NetworkSource.Details,
                        request = { targetUrl ->
                            client.prepareGet(targetUrl) { attributes.put(NO_MIRROR_REWRITE, true) }
                        },
                        decode = { resp -> if (resp.status.isSuccess()) resp.bodyAsText() else null },
                    )
                assertEquals("fresh content", recovered)
                assertEquals(listOf("stale.example", "fresh.example"), visitedHosts)

                // Case 2: Authoritative Direct 404 must terminate immediately without trying m_fresh.
                visitedHosts.clear()
                ProxyManager.setRoutePlan(
                    RoutePlanSnapshot(
                        preference = MirrorPreference.AutoPool(setOf(MirrorConfig.DIRECT_ID, "m_fresh")),
                        catalog = catalog,
                        measuredLatencies = mapOf(MirrorConfig.DIRECT_ID to 5, "m_fresh" to 50),
                    ),
                )
                val missing =
                    runner.runRawGithubHttp(
                        rawUrl = "https://raw.githubusercontent.com/acme/repo/main/MISSING.md",
                        sourcePrefix = "raw",
                        owner = "Test",
                        operationId = "raw-direct-404",
                        source = NetworkSource.Details,
                        request = { targetUrl ->
                            client.prepareGet(targetUrl) { attributes.put(NO_MIRROR_REWRITE, true) }
                        },
                        decode = { resp -> if (resp.status.isSuccess()) resp.bodyAsText() else null },
                    )
                assertNull(missing)
                assertEquals(
                    listOf("raw.githubusercontent.com"),
                    visitedHosts,
                    "Authoritative Direct 404 must stop immediately without probing backup mirrors",
                )
                assertFalse(gateway.isSourceSuspended("raw.githubusercontent.com"))
            } finally {
                client.close()
                ProxyManager.restoreTestSnapshot(saved)
            }
        }
}
