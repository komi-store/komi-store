package zed.rainxch.details.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.local.db.dao.CacheDao
import zed.rainxch.core.data.local.db.entities.CacheEntryEntity
import zed.rainxch.core.data.network.BackendException
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.GatewaySwitchHopException
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.MonotonicClock
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.scheduling.createInMemoryNetworkGateway
import zed.rainxch.core.data.services.LocalizationManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DetailsLatestReleaseGatewayTest {
    private val wireJson =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

    private data class RecordedSignal(
        val egress: NetworkEgress,
        val signal: AdapterSignal,
        val operationId: String?,
    )

    private class RecordingGateway(
        private val delegate: NetworkGateway,
    ) : NetworkGateway by delegate {
        val signals = CopyOnWriteArrayList<RecordedSignal>()
        val admissions = CopyOnWriteArrayList<Pair<String, NetworkGateway.Admission>>()

        override suspend fun admit(
            egress: NetworkEgress,
            context: NetworkAttemptContext,
        ): NetworkGateway.Admission {
            val result = delegate.admit(egress, context)
            admissions += context.operationId to result
            return result
        }

        override suspend fun reportSignal(
            egress: NetworkEgress,
            signal: AdapterSignal,
            context: NetworkAttemptContext?,
        ) {
            signals += RecordedSignal(egress, signal, context?.operationId)
            delegate.reportSignal(egress, signal, context)
        }
    }

    private class InMemoryCacheDao : CacheDao {
        private val entries = LinkedHashMap<String, CacheEntryEntity>()

        override suspend fun getValid(
            key: String,
            now: Long,
        ): CacheEntryEntity? = entries[key]?.takeIf { it.expiresAt > now }

        override suspend fun getAny(key: String): CacheEntryEntity? = entries[key]

        override suspend fun getValidByPrefix(
            prefix: String,
            now: Long,
        ): List<CacheEntryEntity> = entries.values.filter { it.key.startsWith(prefix) && it.expiresAt > now }

        override suspend fun put(entry: CacheEntryEntity) {
            entries[entry.key] = entry
        }

        override suspend fun delete(key: String) {
            entries.remove(key)
        }

        override suspend fun deleteIfMatches(
            key: String,
            cachedAt: Long,
        ) {
            if (entries[key]?.cachedAt == cachedAt) {
                entries.remove(key)
            }
        }

        override suspend fun deleteByPrefix(prefix: String) {
            entries.keys.filter { it.startsWith(prefix) }.forEach { entries.remove(it) }
        }

        override suspend fun deleteExpired(now: Long) {
            entries.entries.removeAll { it.value.expiresAt <= now }
        }

        override suspend fun deleteAll() {
            entries.clear()
        }
    }

    private class StubTokenStore(
        initialSignedIn: Boolean = true,
    ) : TokenStore {
        private val token =
            MutableStateFlow(
                if (initialSignedIn) {
                    GithubDeviceTokenSuccessDto(accessToken = "test-token", tokenType = "bearer")
                } else {
                    null
                },
            )

        override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = token

        override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = token.value

        override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = token.value

        override suspend fun save(token: GithubDeviceTokenSuccessDto) {
            this.token.value = token
        }

        override suspend fun clear() {
            token.value = null
        }

        override suspend fun isTokenExpired(): Boolean = false
    }

    private object NoOpLogger : KomiStoreLogger {
        override fun debug(message: String) = Unit

        override fun info(message: String) = Unit

        override fun warn(
            message: String,
            throwable: Throwable?,
        ) = Unit

        override fun error(
            message: String,
            throwable: Throwable?,
        ) = Unit
    }

    private object StubLocalization : LocalizationManager {
        override fun getCurrentLanguageCode(): String = "en"

        override fun getPrimaryLanguageCode(): String = "en"

        override fun getSystemLanguageTag(): String = "en-US"

        override fun setActiveLanguageTag(tag: String?) = Unit
    }

    private fun releaseDto(
        id: Long,
        tag: String = "v$id.0.0",
        draft: Boolean = false,
        prerelease: Boolean = false,
        publishedAt: String = "2026-01-${id.toString().padStart(2, '0')}T00:00:00Z",
        body: String = "Body for $tag",
    ) = ReleaseNetwork(
        id = id,
        tagName = tag,
        name = "Release $tag",
        draft = draft,
        prerelease = prerelease,
        publishedAt = publishedAt,
        createdAt = publishedAt,
        body = body,
        tarballUrl = "https://github.com/acme/app/tarball/$tag",
        zipballUrl = "https://github.com/acme/app/zipball/$tag",
        htmlUrl = "https://github.com/acme/app/releases/tag/$tag",
        assets = emptyList(),
    )

    private fun mockHttpClient(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): HttpClient =
        HttpClient(MockEngine(handler)) {
            install(ContentNegotiation) {
                json(wireJson)
            }
            defaultRequest {
                url("https://api.github.com")
            }
        }

    private fun newGateway(clockMs: AtomicLong = AtomicLong(1_000L)): RecordingGateway {
        val delegate =
            createInMemoryNetworkGateway(
                monotonicClock =
                    object : MonotonicClock {
                        override val sleepWakeGeneration = MutableStateFlow(0L)

                        override fun nowMs(): Long = clockMs.get()

                        override fun wallNowMs(): Long = clockMs.get()
                    },
            )
        return RecordingGateway(delegate)
    }

    private fun newRepository(
        httpClient: HttpClient,
        gateway: NetworkGateway,
        cacheDao: InMemoryCacheDao = InMemoryCacheDao(),
        signedIn: Boolean = true,
        backendLatestFetcher: (suspend (String, String) -> Result<ReleaseNetwork>)? = null,
        backendReleasesFetcher: (suspend (String, String, Int) -> Result<List<ReleaseNetwork>>)? = null,
        preprocessCounter: AtomicInteger = AtomicInteger(0),
    ): DetailsRepositoryImpl =
        DetailsRepositoryImpl(
            httpClientProvider = { httpClient },
            backendApiClient = null,
            localizationManager = StubLocalization,
            logger = NoOpLogger,
            cacheManager = CacheManager(cacheDao),
            forgejoClientRegistry = null,
            tokenStore = StubTokenStore(signedIn),
            gateway = gateway,
            backendLatestFetcher = backendLatestFetcher,
            backendReleasesFetcher = backendReleasesFetcher,
            markdownPreprocessor = { markdown, _, _ ->
                preprocessCounter.incrementAndGet()
                "processed:$markdown"
            },
        )

    @Test
    fun githubShortEndpoint200ReturnsLatestWithSingleRequestSingleMarkdownPassAndCacheHit() =
        runBlocking {
            val requests = CopyOnWriteArrayList<String>()
            val preprocessCount = AtomicInteger(0)
            val gateway = newGateway()
            val expected = releaseDto(id = 7, tag = "v7.0.0", body = "Release notes")

            val client =
                mockHttpClient { request ->
                    requests += request.url.encodedPathAndQuery
                    respond(
                        content = wireJson.encodeToString(expected),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

            val repo = newRepository(client, gateway, preprocessCounter = preprocessCount)
            val first = repo.getLatestPublishedRelease("acme", "app", "main")
            val second = repo.getLatestPublishedRelease("acme", "app", "main")

            assertNotNull(first)
            assertEquals("v7.0.0", first.tagName)
            assertEquals("processed:Release notes", first.description)
            assertEquals(first, second)
            assertEquals(listOf("/repos/acme/app/releases/latest"), requests)
            assertEquals(1, preprocessCount.get())
            assertEquals(1, gateway.signals.size)
            assertEquals(AdapterSignal.Ok, gateway.signals.single().signal)
            assertEquals(
                NetworkTrafficClass.InteractiveUi,
                gateway.signals
                    .single()
                    .egress.trafficClass,
            )
            client.close()
        }

    @Test
    fun githubShortEndpoint404ReportsSoftGlitchFallsBackToListWithoutBlockingChannelAndPreprocessesOnlySelected() =
        runBlocking {
            val requests = CopyOnWriteArrayList<String>()
            val preprocessCount = AtomicInteger(0)
            val gateway = newGateway()
            val candidates =
                listOf(
                    releaseDto(id = 1, tag = "v1.0.0", publishedAt = "2026-01-01T00:00:00Z"),
                    releaseDto(id = 2, tag = "v2.0.0-rc1", prerelease = true, publishedAt = "2026-01-20T00:00:00Z"),
                    releaseDto(id = 3, tag = "v3.0.0-draft", draft = true, publishedAt = "2026-01-25T00:00:00Z"),
                    releaseDto(id = 4, tag = "v4.0.0", publishedAt = "2026-01-15T00:00:00Z", body = "Winner"),
                    releaseDto(id = 5, tag = "v0.9.0", publishedAt = "2025-12-01T00:00:00Z"),
                    releaseDto(id = 6, tag = "v0.8.0", publishedAt = "2025-11-01T00:00:00Z"),
                    releaseDto(id = 7, tag = "v0.7.0", publishedAt = "2025-10-01T00:00:00Z"),
                    releaseDto(id = 8, tag = "v0.6.0", publishedAt = "2025-09-01T00:00:00Z"),
                    releaseDto(id = 9, tag = "v0.5.0", publishedAt = "2025-08-01T00:00:00Z"),
                    releaseDto(id = 10, tag = "v0.4.0", publishedAt = "2025-07-01T00:00:00Z"),
                )

            val client =
                mockHttpClient { request ->
                    requests += request.url.encodedPathAndQuery
                    if (request.url.encodedPath.endsWith("/releases/latest")) {
                        respond(
                            content = """{"message":"Not Found"}""",
                            status = HttpStatusCode.NotFound,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    } else {
                        respond(
                            content = wireJson.encodeToString(candidates),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }

            val repo = newRepository(client, gateway, preprocessCounter = preprocessCount)
            val result = repo.getLatestPublishedRelease("acme", "app", "main")

            assertNotNull(result)
            assertEquals("v4.0.0", result.tagName)
            assertEquals("processed:Winner", result.description)
            assertEquals(1, preprocessCount.get())
            assertEquals(
                listOf("/repos/acme/app/releases/latest", "/repos/acme/app/releases?per_page=10"),
                requests,
            )
            val probeSignal = gateway.signals.first { it.operationId == "details-latest:acme/app" }.signal
            assertIs<AdapterSignal.SoftGlitch>(probeSignal)

            // Repeated 404 probes across repos must never trip a cooldown or block the GitHub channel.
            repeat(5) { idx ->
                val another = repo.getLatestPublishedRelease("acme", "preonly-$idx", "main")
                assertNotNull(another)
            }
            assertTrue(gateway.admissions.all { it.second is NetworkGateway.Admission.Grant })
            client.close()
        }

    @Test
    fun githubShortEndpointDraftPrereleaseAndMalformedJsonReportSoftGlitchAndFallbackToList() =
        runBlocking {
            val cases =
                listOf(
                    "draft" to wireJson.encodeToString(releaseDto(id = 1, tag = "v1-draft", draft = true)),
                    "prerelease" to wireJson.encodeToString(releaseDto(id = 2, tag = "v2-beta", prerelease = true)),
                    "malformed" to """{"id":"not-a-number","broken":true""",
                )

            for ((repoName, latestPayload) in cases) {
                val requests = CopyOnWriteArrayList<String>()
                val gateway = newGateway()
                val stable = releaseDto(id = 9, tag = "v9.0.0-$repoName")
                val client =
                    mockHttpClient { request ->
                        requests += request.url.encodedPathAndQuery
                        if (request.url.encodedPath.endsWith("/releases/latest")) {
                            respond(
                                content = latestPayload,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        } else {
                            respond(
                                content = wireJson.encodeToString(listOf(stable)),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    }

                val repo = newRepository(client, gateway)
                val resolved = repo.getLatestPublishedRelease("acme", repoName, "main")

                assertNotNull(resolved, "Expected list fallback for case $repoName")
                assertEquals("v9.0.0-$repoName", resolved.tagName)
                assertEquals(2, requests.size, "Expected probe + list fallback for case $repoName")
                val signal = gateway.signals.first { it.operationId == "details-latest:acme/$repoName" }.signal
                assertIs<AdapterSignal.SoftGlitch>(signal)
                client.close()
            }
        }

    @Test
    fun githubShortEndpointTransportFailureReturnsNullWithoutFallbackListRequest() =
        runBlocking {
            val requests = CopyOnWriteArrayList<String>()
            val gateway = newGateway()
            val client =
                mockHttpClient { request ->
                    requests += request.url.encodedPathAndQuery
                    throw IOException("simulated offline socket")
                }

            val repo = newRepository(client, gateway)
            val result = repo.getLatestPublishedRelease("acme", "offline-app", "main")

            assertNull(result)
            assertEquals(listOf("/repos/acme/offline-app/releases/latest"), requests)
            val signal = gateway.signals.single().signal
            assertIs<AdapterSignal.HardFail>(signal)
            assertTrue(signal.isConnectivityError)
            client.close()
        }

    @Test
    fun githubShortEndpointRateLimit429ServesStaleCacheWithoutListFallback() =
        runBlocking {
            val staleCacheDao = InMemoryCacheDao()
            val staleRelease =
                GithubRelease(
                    id = 42L,
                    tagName = "v42.0.0-stale",
                    name = "Stale",
                    publishedAt = "2025-01-01T00:00:00Z",
                    description = "cached",
                    assets = emptyList(),
                    tarballUrl = "https://example.com/tar",
                    zipballUrl = "https://example.com/zip",
                    htmlUrl = "https://example.com/html",
                )
            staleCacheDao.put(
                CacheEntryEntity(
                    key = "details:latest_release:acme/cached-rl",
                    jsonData = wireJson.encodeToString(staleRelease),
                    cachedAt = 1L,
                    expiresAt = 2L,
                ),
            )

            val requests429 = CopyOnWriteArrayList<String>()
            val gateway429 = newGateway()
            val client429 =
                mockHttpClient { request ->
                    requests429 += request.url.encodedPathAndQuery
                    respond(
                        content = """{"message":"API rate limit exceeded"}""",
                        status = HttpStatusCode.TooManyRequests,
                        headers =
                            headersOf(
                                HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                                HttpHeaders.RetryAfter to listOf("60"),
                                HttpHeaders.Date to listOf("Fri, 11 Dec 2026 10:00:00 GMT"),
                            ),
                    )
                }

            val repoWithStale = newRepository(client429, gateway429, cacheDao = staleCacheDao)
            val served = repoWithStale.getLatestPublishedRelease("acme", "cached-rl", "main")
            assertEquals(staleRelease, served)
            assertEquals(listOf("/repos/acme/cached-rl/releases/latest"), requests429)
            val signal429 = assertIs<AdapterSignal.RateLimited>(gateway429.signals.single().signal)
            assertEquals("Fri, 11 Dec 2026 10:00:00 GMT", signal429.httpDateHeader)
            client429.close()
        }

    @Test
    fun githubShortEndpointRateLimit403RemainingZeroRethrowsWithoutListFallback() =
        runBlocking {
            val requests403 = CopyOnWriteArrayList<String>()
            val gateway403 = newGateway()
            val client403 =
                mockHttpClient { request ->
                    requests403 += request.url.encodedPathAndQuery
                    respond(
                        content = """{"message":"rate limit"}""",
                        status = HttpStatusCode.Forbidden,
                        headers =
                            headersOf(
                                HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                                HttpHeaders.Date to listOf("Fri, 11 Dec 2026 10:05:00 GMT"),
                                "X-RateLimit-Remaining" to listOf("0"),
                                "X-RateLimit-Limit" to listOf("60"),
                                "X-RateLimit-Reset" to listOf("9999999999"),
                            ),
                    )
                }

            val repoWithoutStale = newRepository(client403, gateway403)
            val thrown =
                assertFailsWith<RateLimitException> {
                    repoWithoutStale.getLatestPublishedRelease("acme", "no-cache-rl", "main")
                }
            assertEquals("Fri, 11 Dec 2026 10:05:00 GMT", thrown.rateLimitInfo.serverDateHeader)
            assertEquals(listOf("/repos/acme/no-cache-rl/releases/latest"), requests403)
            val signal403 = assertIs<AdapterSignal.RateLimited>(gateway403.signals.single().signal)
            assertEquals("Fri, 11 Dec 2026 10:05:00 GMT", signal403.httpDateHeader)
            client403.close()
        }

    @Test
    fun backendShortEndpoint200And404SoftGlitchFallbackRouteThroughGateway() =
        runBlocking {
            val preprocessCount = AtomicInteger(0)
            val gateway = newGateway()
            val unusedGithubRequests = CopyOnWriteArrayList<String>()
            val githubClient =
                mockHttpClient { request ->
                    unusedGithubRequests += request.url.encodedPathAndQuery
                    respond(content = "{}", status = HttpStatusCode.OK)
                }

            val listCalls = CopyOnWriteArrayList<Triple<String, String, Int>>()
            val repo =
                newRepository(
                    httpClient = githubClient,
                    gateway = gateway,
                    signedIn = true,
                    preprocessCounter = preprocessCount,
                    backendLatestFetcher = { _, name ->
                        when (name) {
                            "be-hit" -> Result.success(releaseDto(id = 11, tag = "v11.0.0-be"))
                            else -> Result.failure(BackendException(404, "not found"))
                        }
                    },
                    backendReleasesFetcher = { owner, name, perPage ->
                        listCalls += Triple(owner, name, perPage)
                        Result.success(
                            listOf(
                                releaseDto(id = 12, tag = "v12.0.0-pre", prerelease = true, publishedAt = "2026-02-01T00:00:00Z"),
                                releaseDto(id = 13, tag = "v13.0.0-be-list", publishedAt = "2026-01-15T00:00:00Z"),
                                releaseDto(id = 14, tag = "v10.0.0-older", publishedAt = "2025-12-01T00:00:00Z"),
                            ),
                        )
                    },
                )

            val hit = repo.getLatestPublishedRelease("acme", "be-hit", "main")
            assertEquals("v11.0.0-be", hit?.tagName)
            assertEquals(0, listCalls.size)
            val beHitSignal = gateway.signals.first { it.operationId == "details-latest-be:acme/be-hit" }
            assertEquals(GatewayNetworkRunner.BACKEND_HOST, beHitSignal.egress.host)
            assertEquals(GatewayNetworkRunner.BACKEND_GROUP, beHitSignal.egress.sourceKey)
            assertEquals(AdapterSignal.Ok, beHitSignal.signal)

            val fallbackList = repo.getLatestPublishedRelease("acme", "be-404", "main")
            assertEquals("v13.0.0-be-list", fallbackList?.tagName)
            assertEquals(listOf(Triple("acme", "be-404", 10)), listCalls)
            val be404Signal = gateway.signals.first { it.operationId == "details-latest-be:acme/be-404" }
            assertIs<AdapterSignal.SoftGlitch>(be404Signal.signal)
            assertEquals(2, preprocessCount.get())
            assertTrue(unusedGithubRequests.isEmpty())
            githubClient.close()
        }

    @Test
    fun backendShortEndpoint502FallsBackToGithubOnlyWhenSignedIn() =
        runBlocking {
            val signedInRequests = CopyOnWriteArrayList<String>()
            val signedInClient =
                mockHttpClient { request ->
                    signedInRequests += request.url.encodedPathAndQuery
                    respond(
                        content = wireJson.encodeToString(releaseDto(id = 99, tag = "v99.0.0-gh")),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            val signedInRepo =
                newRepository(
                    httpClient = signedInClient,
                    gateway = newGateway(),
                    signedIn = true,
                    backendLatestFetcher = { _, _ -> Result.failure(BackendException(502, "bad gateway")) },
                    backendReleasesFetcher = { _, _, _ -> Result.failure(BackendException(502, "bad gateway")) },
                )
            val ghFallback = signedInRepo.getLatestPublishedRelease("acme", "be-502", "main")
            assertEquals("v99.0.0-gh", ghFallback?.tagName)
            assertEquals(listOf("/repos/acme/be-502/releases/latest"), signedInRequests)
            signedInClient.close()

            val signedOutRequests = CopyOnWriteArrayList<String>()
            val signedOutClient =
                mockHttpClient { request ->
                    signedOutRequests += request.url.encodedPathAndQuery
                    respond(content = "{}", status = HttpStatusCode.OK)
                }
            val signedOutRepo =
                newRepository(
                    httpClient = signedOutClient,
                    gateway = newGateway(),
                    signedIn = false,
                    backendLatestFetcher = { _, _ -> Result.failure(BackendException(502, "bad gateway")) },
                    backendReleasesFetcher = { _, _, _ -> Result.failure(BackendException(502, "bad gateway")) },
                )
            assertNull(signedOutRepo.getLatestPublishedRelease("acme", "be-502-anon", "main"))
            assertTrue(signedOutRequests.isEmpty())
            signedOutClient.close()
        }

    @Test
    fun backendGatewayAccessDeniedAlwaysPropagatesAndCanBeServedFromStaleCache() =
        runBlocking {
            val requests = CopyOnWriteArrayList<String>()
            val client =
                mockHttpClient { request ->
                    requests += request.url.encodedPathAndQuery
                    respond(content = "{}", status = HttpStatusCode.OK)
                }
            val deniedFetcher: suspend (String, String) -> Result<ReleaseNetwork> = { _, _ ->
                throw GatewayAccessDeniedException(
                    notice = GatewayAccessNotice.AuthRequired,
                    failureCode = FailureCode.AuthRequired,
                )
            }

            val noStaleRepo =
                newRepository(
                    httpClient = client,
                    gateway = newGateway(),
                    signedIn = true,
                    backendLatestFetcher = deniedFetcher,
                )
            assertFailsWith<GatewayAccessDeniedException> {
                noStaleRepo.getLatestPublishedRelease("acme", "denied", "main")
            }
            assertTrue(requests.isEmpty())

            val staleRelease =
                GithubRelease(
                    id = 77L,
                    tagName = "v77.0.0-stale",
                    name = "Stale",
                    publishedAt = "2025-01-01T00:00:00Z",
                    description = "cached",
                    assets = emptyList(),
                    tarballUrl = "https://example.com/tar",
                    zipballUrl = "https://example.com/zip",
                    htmlUrl = "https://example.com/html",
                )
            val staleDao = InMemoryCacheDao()
            staleDao.put(
                CacheEntryEntity(
                    key = "details:latest_release:acme/denied-stale",
                    jsonData = wireJson.encodeToString(staleRelease),
                    cachedAt = 1L,
                    expiresAt = 2L,
                ),
            )
            val staleRepo =
                newRepository(
                    httpClient = client,
                    gateway = newGateway(),
                    cacheDao = staleDao,
                    signedIn = true,
                    backendLatestFetcher = deniedFetcher,
                )
            assertEquals(staleRelease, staleRepo.getLatestPublishedRelease("acme", "denied-stale", "main"))
            assertTrue(requests.isEmpty())
            client.close()
        }

    @Test
    fun backendSwitchHopFallsBackToGithubWhenSignedInAndRethrowsWhenAnonymous() =
        runBlocking {
            val signedInRequests = CopyOnWriteArrayList<String>()
            val signedInClient =
                mockHttpClient { request ->
                    signedInRequests += request.url.encodedPathAndQuery
                    respond(
                        content = wireJson.encodeToString(releaseDto(id = 31, tag = "v31.0.0-gh")),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            val switchHop: suspend (String, String) -> Result<ReleaseNetwork> = { _, _ ->
                throw GatewaySwitchHopException(FailureCode.ResourceStuck, reason = "switch hop")
            }
            val signedInRepo =
                newRepository(
                    httpClient = signedInClient,
                    gateway = newGateway(),
                    signedIn = true,
                    backendLatestFetcher = switchHop,
                )
            assertEquals(
                "v31.0.0-gh",
                signedInRepo.getLatestPublishedRelease("acme", "switch-hop", "main")?.tagName,
            )
            assertEquals(listOf("/repos/acme/switch-hop/releases/latest"), signedInRequests)
            signedInClient.close()

            val signedOutRequests = CopyOnWriteArrayList<String>()
            val signedOutClient =
                mockHttpClient { request ->
                    signedOutRequests += request.url.encodedPathAndQuery
                    respond(content = "{}", status = HttpStatusCode.OK)
                }
            val signedOutRepo =
                newRepository(
                    httpClient = signedOutClient,
                    gateway = newGateway(),
                    signedIn = false,
                    backendLatestFetcher = switchHop,
                )
            assertFailsWith<GatewaySwitchHopException> {
                signedOutRepo.getLatestPublishedRelease("acme", "switch-hop-anon", "main")
            }
            assertTrue(signedOutRequests.isEmpty())
            signedOutClient.close()
        }
}
