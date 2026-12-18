package zed.rainxch.home.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.local.db.dao.CacheDao
import zed.rainxch.core.data.local.db.entities.CacheEntryEntity
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.DiscoveryAuxClientProvider
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.TokenValidation
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.RateLimitRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.home.data.data_source.CachedRepositoriesDataSource
import zed.rainxch.home.data.data_source.impl.CachedRepositoriesDataSourceImpl
import zed.rainxch.home.data.dto.CachedGithubOwner
import zed.rainxch.home.data.dto.CachedGithubRepoSummary
import zed.rainxch.home.data.dto.CachedRepoResponse
import zed.rainxch.home.domain.model.TopicCategory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HomeRepositoryForceRefreshTest {
    private class InMemoryCacheDao : CacheDao {
        private val rows = mutableMapOf<String, CacheEntryEntity>()

        fun expireAll() {
            rows.replaceAll { _, entry -> entry.copy(expiresAt = 0L) }
        }

        override suspend fun getValid(
            key: String,
            now: Long,
        ): CacheEntryEntity? = rows[key]?.takeIf { it.expiresAt > now }

        override suspend fun getAny(key: String): CacheEntryEntity? = rows[key]

        override suspend fun getValidByPrefix(
            prefix: String,
            now: Long,
        ): List<CacheEntryEntity> = rows.values.filter { it.key.startsWith(prefix) && it.expiresAt > now }

        override suspend fun put(entry: CacheEntryEntity) {
            rows[entry.key] = entry
        }

        override suspend fun delete(key: String) {
            rows.remove(key)
        }

        override suspend fun deleteIfMatches(
            key: String,
            cachedAt: Long,
        ) {
            if (rows[key]?.cachedAt == cachedAt) rows.remove(key)
        }

        override suspend fun deleteByPrefix(prefix: String) {
            rows.keys.removeAll { it.startsWith(prefix) }
        }

        override suspend fun deleteExpired(now: Long) {
            rows.entries.removeAll { it.value.expiresAt <= now }
        }

        override suspend fun deleteAll() {
            rows.clear()
        }
    }

    private class RecordingGateway : NetworkGateway {
        override val config = NetworkGatewayConfig()
        override val availabilitySignals = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        override val statusFlow = MutableStateFlow(GatewayUiStatus())
        override val networkGeneration = 0L

        val admitted = CopyOnWriteArrayList<Pair<NetworkEgress, NetworkAttemptContext>>()
        val signals = CopyOnWriteArrayList<Pair<NetworkEgress, AdapterSignal>>()
        val releasedCount = AtomicInteger(0)
        private val nextLeaseId = AtomicLong(1L)

        override suspend fun admit(
            egress: NetworkEgress,
            context: NetworkAttemptContext,
        ): NetworkGateway.Admission {
            admitted += egress to context
            val ctor = NetworkGateway.Lease::class.java.getDeclaredConstructor(Long::class.javaPrimitiveType)
            ctor.isAccessible = true
            return NetworkGateway.Admission.Grant(ctor.newInstance(nextLeaseId.getAndIncrement()))
        }

        override suspend fun release(lease: NetworkGateway.Lease) {
            releasedCount.incrementAndGet()
        }

        override suspend fun reportSignal(
            egress: NetworkEgress,
            signal: AdapterSignal,
            context: NetworkAttemptContext?,
        ) {
            signals += egress to signal
        }

        override suspend fun acquireAuthFreeze(
            scope: AuthFreezeLease.Scope,
            timeoutMs: Long,
        ): AuthFreezeLease = throw UnsupportedOperationException()

        override suspend fun onNetworkGenerationChanged() = Unit

        override suspend fun resetSoftState() = Unit

        override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = false
    }

    @Test
    fun homeRepositoryForceRefreshBypassesRoomCacheAndForwardsFlag() =
        runBlocking {
            val fetchCalls = AtomicInteger(0)
            val observedForceFlags = CopyOnWriteArrayList<Boolean>()
            var cachedInMemory: CachedRepoResponse? = null
            val fakeDataSource =
                object : CachedRepositoriesDataSource {
                    override suspend fun getCachedTrendingRepos(
                        platform: DiscoveryPlatform,
                        forceRefresh: Boolean,
                    ): CachedRepoResponse {
                        observedForceFlags += forceRefresh
                        if (!forceRefresh && cachedInMemory != null) {
                            return cachedInMemory!!
                        }
                        val call = fetchCalls.incrementAndGet()
                        return sampleCachedResponse("repo-v$call").also { cachedInMemory = it }
                    }

                    override suspend fun getCachedHotReleaseRepos(
                        platform: DiscoveryPlatform,
                        forceRefresh: Boolean,
                    ): CachedRepoResponse? = null

                    override suspend fun getCachedMostPopularRepos(
                        platform: DiscoveryPlatform,
                        forceRefresh: Boolean,
                    ): CachedRepoResponse? = null

                    override suspend fun getCachedTopicRepos(
                        topic: TopicCategory,
                        platform: DiscoveryPlatform,
                        forceRefresh: Boolean,
                    ): CachedRepoResponse? = null
                }

            val clientProvider = createTestClientProvider()
            try {
                val repo =
                    HomeRepositoryImpl(
                        clientProvider = clientProvider,
                        devicePlatform = Platform.ANDROID,
                        cachedDataSource = fakeDataSource,
                        logger = NoOpLogger,
                        cacheManager = CacheManager(InMemoryCacheDao()),
                        gateway = RecordingGateway(),
                    )

                val first =
                    repo
                        .getTrendingRepositories(
                            platforms = setOf(DiscoveryPlatform.Android),
                            page = 1,
                            forceRefresh = false,
                        ).toList()
                        .last()
                assertEquals("repo-v1", first.repos.single().name)
                assertEquals(1, fetchCalls.get())

                val secondCached =
                    repo
                        .getTrendingRepositories(
                            platforms = setOf(DiscoveryPlatform.Android),
                            page = 1,
                            forceRefresh = false,
                        ).toList()
                        .last()
                assertEquals("repo-v1", secondCached.repos.single().name)
                assertEquals(1, fetchCalls.get())

                val thirdForced =
                    repo
                        .getTrendingRepositories(
                            platforms = setOf(DiscoveryPlatform.Android),
                            page = 1,
                            forceRefresh = true,
                        ).toList()
                        .last()
                assertEquals("repo-v2", thirdForced.repos.single().name)
                assertEquals(2, fetchCalls.get())
                assertEquals(listOf(false, false, true), observedForceFlags.toList())
            } finally {
                clientProvider.close()
            }
        }

    @Test
    fun homeCandidateReleaseVerificationRunsInTwelveItemBatchesAndStopsAtDesiredCount() =
        runBlocking {
            val releaseCalls = AtomicInteger(0)
            val gateway = RecordingGateway()
            val provider =
                createMockGithubProvider { request ->
                    if (request.url.encodedPath.endsWith("/search/repositories")) {
                        respond(
                            content = homeSearchResponseJson(30),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    } else {
                        releaseCalls.incrementAndGet()
                        respond(
                            content = HOME_RELEASE_RESPONSE,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }
            try {
                val repo =
                    HomeRepositoryImpl(
                        clientProvider = provider,
                        devicePlatform = Platform.ANDROID,
                        cachedDataSource = nullCachedDataSource(),
                        logger = NoOpLogger,
                        cacheManager = CacheManager(InMemoryCacheDao()),
                        gateway = gateway,
                    )
                val emissions =
                    repo
                        .getTrendingRepositories(
                            platforms = setOf(DiscoveryPlatform.Android),
                            page = 1,
                            forceRefresh = true,
                        ).toList()
                assertEquals(10, emissions.sumOf { it.repos.size })
                assertEquals(12, releaseCalls.get())
                val releaseAdmissions = gateway.admitted.filter { it.second.operationId.startsWith("home-releases:") }
                assertTrue(releaseAdmissions.isNotEmpty())
                assertTrue(releaseAdmissions.all { !it.second.userInitiated })
                val searchAdmissions = gateway.admitted.filter { it.second.operationId == "home-search:trending:1" }
                assertTrue(searchAdmissions.all { it.second.userInitiated })
            } finally {
                provider.close()
            }
        }

    @Test
    @Suppress("LongMethod")
    fun homeSearchRateLimitServesStaleCacheAndWithoutStaleSurfacesRateLimit() =
        runBlocking<Unit> {
            val failSearch =
                java.util.concurrent.atomic
                    .AtomicBoolean(false)
            val provider =
                createMockGithubProvider { request ->
                    if (request.url.encodedPath.endsWith("/search/repositories")) {
                        if (failSearch.get()) {
                            respond(
                                content = "slow down",
                                status = HttpStatusCode.TooManyRequests,
                                headers = headersOf(HttpHeaders.RetryAfter, "11"),
                            )
                        } else {
                            respond(
                                content = homeSearchResponseJson(1),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    } else {
                        respond(
                            content = HOME_RELEASE_RESPONSE,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }
            try {
                val dao = InMemoryCacheDao()
                val repo =
                    HomeRepositoryImpl(
                        clientProvider = provider,
                        devicePlatform = Platform.ANDROID,
                        cachedDataSource = nullCachedDataSource(),
                        logger = NoOpLogger,
                        cacheManager = CacheManager(dao),
                        gateway = RecordingGateway(),
                    )
                val first =
                    repo
                        .getTrendingRepositories(
                            platforms = setOf(DiscoveryPlatform.Android),
                            page = 1,
                            forceRefresh = false,
                        ).toList()
                assertEquals(1, first.sumOf { it.repos.size })
                dao.expireAll()
                failSearch.set(true)

                val stale =
                    repo
                        .getTrendingRepositories(
                            platforms = setOf(DiscoveryPlatform.Android),
                            page = 1,
                            forceRefresh = true,
                        ).toList()
                assertEquals(1, stale.sumOf { it.repos.size })

                val noStaleRepo =
                    HomeRepositoryImpl(
                        clientProvider = provider,
                        devicePlatform = Platform.ANDROID,
                        cachedDataSource = nullCachedDataSource(),
                        logger = NoOpLogger,
                        cacheManager = CacheManager(InMemoryCacheDao()),
                        gateway = RecordingGateway(),
                    )
                assertFailsWith<RateLimitException> {
                    noStaleRepo
                        .getTrendingRepositories(
                            platforms = setOf(DiscoveryPlatform.Android),
                            page = 1,
                            forceRefresh = true,
                        ).toList()
                }
            } finally {
                provider.close()
            }
        }

    @Test
    fun cachedDataSourceForceRefreshBypassesOneHourMemoryCacheAndRoutesViaGateway() =
        runBlocking {
            val httpHits = AtomicInteger(0)
            val (backendClient, mockHttpClient) = createMockBackendClient(httpHits)
            val gateway = RecordingGateway()
            val auxProvider = DiscoveryAuxClientProvider.fixed(mockHttpClient)
            try {
                val dataSource =
                    CachedRepositoriesDataSourceImpl(
                        backendApiClient = backendClient,
                        auxClientProvider = auxProvider,
                        logger = NoOpLogger,
                        gateway = gateway,
                    )

                val first = dataSource.getCachedTrendingRepos(DiscoveryPlatform.Android, forceRefresh = false)
                assertNotNull(first)
                assertEquals("fresh-1", first.repositories.single().name)
                assertEquals(1, httpHits.get())

                val cached = dataSource.getCachedTrendingRepos(DiscoveryPlatform.Android, forceRefresh = false)
                assertNotNull(cached)
                assertEquals("fresh-1", cached.repositories.single().name)
                assertEquals(1, httpHits.get())

                val refreshed = dataSource.getCachedTrendingRepos(DiscoveryPlatform.Android, forceRefresh = true)
                assertNotNull(refreshed)
                assertEquals("fresh-2", refreshed.repositories.single().name)
                assertEquals(2, httpHits.get())

                assertEquals(2, gateway.admitted.size)
                assertEquals(NetworkTrafficClass.InteractiveUi, gateway.admitted[0].first.trafficClass)
                assertFalse(gateway.admitted[0].second.userInitiated)
                assertTrue(gateway.admitted[1].second.userInitiated)
                assertEquals(2, gateway.releasedCount.get())
            } finally {
                mockHttpClient.close()
                backendClient.close()
            }
        }

    @Test
    fun cachedDataSourceOfflineFallbackFake200HtmlReportsHardFailInsteadOfOk() =
        runBlocking {
            val failingBackendEngine =
                MockEngine {
                    respond("backend down", HttpStatusCode.InternalServerError)
                }
            val backendHttpClient = HttpClient(failingBackendEngine)
            val backendClient = BackendApiClient(MutableStateFlow(ProxyConfig.None), NoOpTokenStore)
            val httpClientField = BackendApiClient::class.java.getDeclaredField("httpClient")
            httpClientField.isAccessible = true
            (httpClientField.get(backendClient) as HttpClient).close()
            httpClientField.set(backendClient, backendHttpClient)

            val fakeHtmlAuxClient =
                HttpClient(
                    MockEngine {
                        respond(
                            content = "<html><body>Captive Portal Hijack</body></html>",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString()),
                        )
                    },
                )
            val gateway = RecordingGateway()
            val auxProvider = DiscoveryAuxClientProvider.fixed(fakeHtmlAuxClient)
            try {
                val dataSource =
                    CachedRepositoriesDataSourceImpl(
                        backendApiClient = backendClient,
                        auxClientProvider = auxProvider,
                        logger = NoOpLogger,
                        gateway = gateway,
                    )

                val result = dataSource.getCachedTrendingRepos(DiscoveryPlatform.Android, forceRefresh = true)
                assertEquals(null, result)

                val offlineSignals = gateway.signals.filter { it.first.credentialGroup.startsWith("offline:") }
                assertTrue(offlineSignals.isNotEmpty(), "Expected offline fallback signal")
                assertTrue(offlineSignals.none { it.second == AdapterSignal.Ok })
                assertTrue(
                    offlineSignals.all { signal ->
                        val hardFail = signal.second as? AdapterSignal.HardFail
                        hardFail != null && hardFail.reason == "invalidPayload"
                    },
                )
            } finally {
                fakeHtmlAuxClient.close()
                backendHttpClient.close()
                backendClient.close()
            }
        }

    private fun createMockBackendClient(httpHits: AtomicInteger): Pair<BackendApiClient, HttpClient> {
        val mockEngine =
            MockEngine {
                val hit = httpHits.incrementAndGet()
                val jsonBody =
                    """
                    [
                      {
                        "id": 100,
                        "name": "fresh-$hit",
                        "fullName": "acme/fresh-$hit",
                        "owner": { "login": "acme", "avatarUrl": "https://example.invalid/a.png" },
                        "description": "demo",
                        "defaultBranch": "main",
                        "htmlUrl": "https://github.com/acme/fresh-$hit",
                        "stargazersCount": 42,
                        "forksCount": 3,
                        "openIssuesCount": 1,
                        "updatedAt": "2026-01-01T00:00:00Z",
                        "hasInstallersAndroid": true
                      }
                    ]
                    """.trimIndent()
                respond(
                    content = jsonBody,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        val mockHttpClient =
            HttpClient(mockEngine) {
                install(ContentNegotiation) {
                    json(Json { ignoreUnknownKeys = true })
                }
            }
        val backendClient = BackendApiClient(MutableStateFlow(ProxyConfig.None), NoOpTokenStore)
        val httpClientField = BackendApiClient::class.java.getDeclaredField("httpClient")
        httpClientField.isAccessible = true
        (httpClientField.get(backendClient) as HttpClient).close()
        httpClientField.set(backendClient, mockHttpClient)
        return backendClient to mockHttpClient
    }

    private fun sampleCachedResponse(name: String): CachedRepoResponse =
        CachedRepoResponse(
            platform = "android",
            lastUpdated = "2026-01-01T00:00:00Z",
            totalCount = 1,
            repositories =
                listOf(
                    CachedGithubRepoSummary(
                        id = 1L,
                        name = name,
                        fullName = "acme/$name",
                        owner = CachedGithubOwner(login = "acme", avatarUrl = "https://example.invalid/a.png"),
                        description = "demo",
                        defaultBranch = "main",
                        htmlUrl = "https://github.com/acme/$name",
                        stargazersCount = 10,
                        forksCount = 2,
                        language = "Kotlin",
                        topics = emptyList(),
                        releasesUrl = "",
                        updatedAt = "2026-01-01T00:00:00Z",
                        availablePlatforms = listOf(DiscoveryPlatform.Android),
                    ),
                ),
        )

    private fun createTestClientProvider(): GitHubClientProvider =
        GitHubClientProvider(
            tokenStore = NoOpTokenStore,
            rateLimitRepository = NoOpRateLimitRepo,
            userSessionRepository = NoOpUserSessionRepo,
            hostTokenRepository = NoOpHostTokenRepo,
            proxyConfigFlow = MutableStateFlow(ProxyConfig.None),
        )

    private fun createMockGithubProvider(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): GitHubClientProvider {
        val provider = createTestClientProvider()
        val mockClient =
            HttpClient(MockEngine(handler)) {
                install(ContentNegotiation) {
                    json(Json { ignoreUnknownKeys = true })
                }
            }
        val field = GitHubClientProvider::class.java.getDeclaredField("currentClient")
        field.isAccessible = true
        (field.get(provider) as HttpClient).close()
        field.set(provider, mockClient)
        return provider
    }

    private fun nullCachedDataSource(): CachedRepositoriesDataSource =
        object : CachedRepositoriesDataSource {
            override suspend fun getCachedTrendingRepos(
                platform: DiscoveryPlatform,
                forceRefresh: Boolean,
            ): CachedRepoResponse? = null

            override suspend fun getCachedHotReleaseRepos(
                platform: DiscoveryPlatform,
                forceRefresh: Boolean,
            ): CachedRepoResponse? = null

            override suspend fun getCachedMostPopularRepos(
                platform: DiscoveryPlatform,
                forceRefresh: Boolean,
            ): CachedRepoResponse? = null

            override suspend fun getCachedTopicRepos(
                topic: TopicCategory,
                platform: DiscoveryPlatform,
                forceRefresh: Boolean,
            ): CachedRepoResponse? = null
        }

    private fun homeSearchResponseJson(count: Int): String =
        buildString {
            append("""{"total_count":""").append(count).append(""","incomplete_results":false,"items":[""")
            repeat(count) { index ->
                if (index > 0) append(',')
                append(
                    """
                    {
                      "id": ${2000 + index},
                      "name": "home-$index",
                      "full_name": "acme/home-$index",
                      "owner": {"id": 1, "login": "acme", "avatar_url": "https://example.invalid/a.png", "html_url": "https://github.com/acme"},
                      "description": "demo",
                      "default_branch": "main",
                      "stargazers_count": 100,
                      "forks_count": 5,
                      "open_issues_count": 1,
                      "language": "Kotlin",
                      "html_url": "https://github.com/acme/home-$index",
                      "releases_url": "https://api.github.com/repos/acme/home-$index/releases{/id}",
                      "updated_at": "2026-01-01T00:00:00Z"
                    }
                    """.trimIndent(),
                )
            }
            append("]}")
        }

    private companion object {
        val HOME_RELEASE_RESPONSE =
            """
            [
              {
                "draft": false,
                "prerelease": false,
                "assets": [{"name": "home.apk"}],
                "published_at": "2026-01-01T00:00:00Z"
              }
            ]
            """.trimIndent()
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

    private object NoOpTokenStore : TokenStore {
        override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = emptyFlow()

        override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = null

        override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = null

        override suspend fun save(token: GithubDeviceTokenSuccessDto) = Unit

        override suspend fun clear() = Unit

        override suspend fun isTokenExpired(): Boolean = false
    }

    private object NoOpRateLimitRepo : RateLimitRepository {
        override val rateLimitState = MutableStateFlow<RateLimitInfo?>(null)
        override val rateLimitExhaustedEvent = MutableSharedFlow<RateLimitInfo>()

        override fun updateRateLimit(
            rateLimitInfo: RateLimitInfo?,
            notifyExhausted: Boolean,
        ) = Unit

        override fun getCurrentRateLimit(): RateLimitInfo? = null

        override fun isCurrentlyLimited(): Boolean = false

        override fun clear() = Unit
    }

    private object NoOpUserSessionRepo : UserSessionRepository {
        override fun isUserLoggedIn(): Flow<Boolean> = MutableStateFlow(false)

        override fun getUser(): Flow<UserProfile?> = MutableStateFlow(null)

        override suspend fun isCurrentlyUserLoggedIn(): Boolean = false

        override val lastKnownSession: SessionSnapshot? = null

        override suspend fun primeSession() = Unit

        override fun clearLastKnownSession() = Unit

        override val sessionExpiredEvent = MutableSharedFlow<Unit>()

        override suspend fun notifySessionExpired(tokenKey: String?) = Unit

        override suspend fun notifyRequestSucceeded(tokenKey: String?) = Unit

        override suspend fun logout() = Unit
    }

    private object NoOpHostTokenRepo : HostTokenRepository {
        override fun observeAll(): Flow<List<HostToken>> = MutableStateFlow(emptyList())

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
