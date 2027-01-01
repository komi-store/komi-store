package zed.rainxch.search.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.local.db.dao.CacheDao
import zed.rainxch.core.data.local.db.entities.CacheEntryEntity
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.model.account.TokenValidation
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.repository.PaginatedDiscoveryRepositories
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.domain.model.ProgrammingLanguage
import zed.rainxch.domain.model.SortBy
import zed.rainxch.domain.model.SortOrder
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchRepositoryCancellationTest {
    private object EmptyCacheDao : CacheDao {
        override suspend fun getValid(
            key: String,
            now: Long,
        ): CacheEntryEntity? = null

        override suspend fun getAny(key: String): CacheEntryEntity? = null

        override suspend fun getValidByPrefix(
            prefix: String,
            now: Long,
        ): List<CacheEntryEntity> = emptyList()

        override suspend fun put(entry: CacheEntryEntity) = Unit

        override suspend fun delete(key: String) = Unit

        override suspend fun deleteIfMatches(
            key: String,
            cachedAt: Long,
        ) = Unit

        override suspend fun deleteByPrefix(prefix: String) = Unit

        override suspend fun deleteExpired(now: Long) = Unit

        override suspend fun deleteAll() = Unit
    }

    @Test
    fun verifyBatchRethrowsCancellationExceptionInsteadOfSwallowingToNull() =
        runBlocking {
            val verifyStarted = CompletableDeferred<Unit>()
            val verifyCancelled = CompletableDeferred<Boolean>()
            val fixture = createFixture(verifyStarted, verifyCancelled)
            try {
                val job =
                    async {
                        fixture.repo
                            .searchRepositories(
                                query = "demo",
                                platform = DiscoveryPlatform.Android,
                                language = ProgrammingLanguage.All,
                                sortBy = SortBy.BestMatch,
                                sortOrder = SortOrder.Descending,
                                page = 1,
                            ).collect()
                    }
                withTimeout(5_000L) { verifyStarted.await() }
                job.cancel()

                assertFailsWith<CancellationException> { job.await() }
                assertTrue(withTimeout(5_000L) { verifyCancelled.await() })
            } finally {
                fixture.close()
            }
        }

    @Test
    fun fallbackChecksTwentyCandidatesAtATimeAndKeepsReleaseChecksNonUserInitiated() =
        runBlocking {
            val releaseCalls = AtomicInteger(0)
            val gateway = RecordingGateway()
            val tokenStore = MutableTokenStore(null)
            val fixture =
                createRepoWith(
                    tokenStore = tokenStore,
                    gateway = gateway,
                    githubHandler = { request ->
                        val path = request.url.encodedPath
                        if (path.endsWith("/search/repositories")) {
                            respond(
                                content = searchResponseJson(30),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        } else {
                            releaseCalls.incrementAndGet()
                            respond(
                                content = RELEASE_WITH_APK_RESPONSE,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    },
                )
            try {
                val result =
                    fixture.repo
                        .searchRepositories(
                            query = "demo",
                            platform = DiscoveryPlatform.Android,
                            language = ProgrammingLanguage.All,
                            sortBy = SortBy.BestMatch,
                            sortOrder = SortOrder.Descending,
                            page = 1,
                        ).toList()
                assertEquals(20, result.sumOf { it.repos.size })
                assertEquals(20, releaseCalls.get())
                val verifyAdmissions = gateway.admissions.filter { it.first.startsWith("search-verify:") }
                assertTrue(verifyAdmissions.isNotEmpty())
                assertTrue(verifyAdmissions.all { !it.second })
                assertTrue(
                    gateway.admissions.any { it.first == "search-github:1" && it.second },
                    "first fallback search page must be user-initiated",
                )
                assertTrue(result.last().hasMore)

                val rest = fixture.repo.search(result.last().nextPageIndex).toList()
                assertEquals((20 until 30).map { "app-$it" }, rest.flatMap { page -> page.repos.map { it.name } })
                assertFalse(rest.last().hasMore)
                assertEquals(30, releaseCalls.get())
                assertEquals(1, gateway.admissions.count { it.first.startsWith("search-github:") })
            } finally {
                fixture.close()
            }
        }

    @Test
    fun candidateFailureDoesNotWriteNegativeReleaseCacheAnd429SurfacesAsRateLimit() =
        runBlocking {
            val releaseCalls = AtomicInteger(0)
            val tokenStore = MutableTokenStore(null)
            val ioFixture =
                createRepoWith(
                    tokenStore = tokenStore,
                    githubHandler = { request ->
                        if (request.url.encodedPath.endsWith("/search/repositories")) {
                            respond(
                                content = searchResponseJson(1),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        } else {
                            releaseCalls.incrementAndGet()
                            throw IOException("offline")
                        }
                    },
                )
            try {
                assertFailsWith<IOException> { ioFixture.repo.search(1).toList() }
                assertFailsWith<IOException> { ioFixture.repo.search(1).toList() }
                assertEquals(2, releaseCalls.get())
            } finally {
                ioFixture.close()
            }

            val rateLimitCalls = AtomicInteger(0)
            val rateFixture =
                createRepoWith(
                    tokenStore = tokenStore,
                    githubHandler = { request ->
                        if (request.url.encodedPath.endsWith("/search/repositories")) {
                            respond(
                                content = searchResponseJson(1),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        } else {
                            rateLimitCalls.incrementAndGet()
                            respond(
                                "slow down",
                                HttpStatusCode.TooManyRequests,
                                headers = headersOf(HttpHeaders.RetryAfter, "9"),
                            )
                        }
                    },
                )
            try {
                assertFailsWith<RateLimitException> { rateFixture.repo.search(1).toList() }
                assertFailsWith<RateLimitException> { rateFixture.repo.search(1).toList() }
                assertEquals(2, rateLimitCalls.get())
            } finally {
                rateFixture.close()
            }
        }

    @Test
    fun aRefusedReleaseCheckSkipsOnlyItsRepoAndIsAskedAgain() =
        runBlocking {
            val gateway = RecordingGateway(refused = "search-verify:acme/app-0")
            val fixture =
                createRepoWith(
                    tokenStore = MutableTokenStore(null),
                    cacheDao = InMemoryCacheDao(),
                    gateway = gateway,
                    githubHandler = { request ->
                        val isSearch = request.url.encodedPath.endsWith("/search/repositories")
                        respond(
                            content = if (isSearch) searchResponseJson(3) else RELEASE_WITH_APK_RESPONSE,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                )
            try {
                val names =
                    fixture.repo
                        .search(1)
                        .toList()
                        .flatMap { page -> page.repos.map { it.name } }
                assertEquals(listOf("app-1", "app-2"), names)

                gateway.refused = null
                val retried =
                    fixture.repo
                        .search(1)
                        .toList()
                        .flatMap { page -> page.repos.map { it.name } }
                assertEquals(listOf("app-0", "app-1", "app-2"), retried)
                assertEquals(1, gateway.admissions.count { it.first == "search-verify:acme/app-1" })
            } finally {
                fixture.close()
            }
        }

    @Test
    fun aStepWithoutAnswersFailsInsteadOfEndingTheListAndIsLoadedOnRetry() =
        runBlocking {
            var isOffline = false
            val gateway = RecordingGateway()
            val fixture =
                createRepoWith(
                    tokenStore = MutableTokenStore(null),
                    gateway = gateway,
                    githubHandler = { request ->
                        if (isOffline) throw IOException("offline")
                        val isSearch = request.url.encodedPath.endsWith("/search/repositories")
                        respond(
                            content = if (isSearch) searchResponseJson(60) else RELEASE_WITH_APK_RESPONSE,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                )
            try {
                assertEquals(
                    2,
                    fixture.repo
                        .search(1)
                        .toList()
                        .last()
                        .nextPageIndex,
                )

                isOffline = true
                val sent = mutableListOf<PaginatedDiscoveryRepositories>()
                assertFailsWith<IOException> { fixture.repo.search(2).collect { sent += it } }
                assertTrue(sent.all { it.repos.isEmpty() && it.hasMore && it.nextPageIndex == 2 }, "$sent")

                isOffline = false
                val retried = fixture.repo.search(2).toList()
                assertEquals((20 until 40).map { "app-$it" }, retried.flatMap { page -> page.repos.map { it.name } })
                assertEquals(3, retried.last().nextPageIndex)
                assertEquals(1, gateway.admissions.count { it.first.startsWith("search-github:") })
            } finally {
                fixture.close()
            }
        }

    @Test
    fun aStepWithMostChecksFailedKeepsTheFoundAppsAndRetryAsksOnlyForTheRest() =
        runBlocking {
            var isOffline = true
            val releaseCalls = AtomicInteger(0)
            val fixture =
                createRepoWith(
                    tokenStore = MutableTokenStore(null),
                    githubHandler = { request ->
                        val index =
                            request.url.encodedPath
                                .substringAfter("/app-", "")
                                .substringBefore('/')
                                .toIntOrNull()
                        if (index != null) releaseCalls.incrementAndGet()
                        if (isOffline && index != null && index >= 5) throw IOException("offline")
                        respond(
                            content = if (index == null) searchResponseJson(20) else RELEASE_WITH_APK_RESPONSE,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                )
            try {
                val sent = mutableListOf<PaginatedDiscoveryRepositories>()
                assertFailsWith<IOException> { fixture.repo.search(1).collect { sent += it } }
                assertEquals((0 until 5).map { "app-$it" }, sent.flatMap { page -> page.repos.map { it.name } })
                assertEquals(1, sent.last().nextPageIndex)

                isOffline = false
                val retried = fixture.repo.search(1).toList()
                assertEquals((0 until 20).map { "app-$it" }, retried.flatMap { page -> page.repos.map { it.name } })
                assertEquals(35, releaseCalls.get())
            } finally {
                fixture.close()
            }
        }

    @Test
    fun aRepoThatIsGoneCountsAsAnswered() =
        runBlocking {
            val fixture =
                createRepoWith(
                    tokenStore = MutableTokenStore(null),
                    githubHandler = { request ->
                        val isSearch = request.url.encodedPath.endsWith("/search/repositories")
                        respond(
                            content = if (isSearch) searchResponseJson(1) else "",
                            status = if (isSearch) HttpStatusCode.OK else HttpStatusCode.NotFound,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                )
            try {
                val page =
                    fixture.repo
                        .search(1)
                        .toList()
                        .single()
                assertTrue(page.repos.isEmpty())
                assertFalse(page.hasMore)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun aRefusedPrivateSearchKeepsThePublicResultsAndIsAskedAgain() =
        runBlocking {
            val gateway = RecordingGateway(refused = "search-private:demo")
            val token = GithubDeviceTokenSuccessDto(accessToken = "token-a", tokenType = "bearer")
            val fixture =
                createRepoWith(
                    tokenStore = MutableTokenStore(token),
                    cacheDao = InMemoryCacheDao(),
                    gateway = gateway,
                    githubHandler = { request ->
                        val isSearch = request.url.encodedPath.endsWith("/search/repositories")
                        respond(
                            content = if (isSearch) searchResponseJson(1) else RELEASE_WITH_APK_RESPONSE,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                )
            try {
                val names =
                    fixture.repo
                        .search(1)
                        .toList()
                        .flatMap { page -> page.repos.map { it.name } }
                assertEquals(listOf("app-0"), names)

                gateway.refused = null
                fixture.repo.search(1).toList()
                assertEquals(2, gateway.admissions.count { it.first == "search-private:demo" })
            } finally {
                fixture.close()
            }
        }

    @Test
    fun aRefusedCheckKeepsTheOtherGithubHitsBelowTheIndex() =
        runBlocking {
            val fixture =
                createRepoWith(
                    tokenStore = MutableTokenStore(null),
                    gateway = RecordingGateway(refused = "search-verify-be:acme/app-0"),
                    configureBackend = {
                        install(ContentNegotiation) {
                            json(Json { ignoreUnknownKeys = true })
                        }
                    },
                    backendHandler = { request ->
                        val isSearch = request.url.encodedPath.endsWith("/search")
                        respond(
                            content = if (isSearch) EMPTY_INDEX_RESPONSE else BACKEND_RELEASE_WITH_APK_RESPONSE,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                    githubHandler = {
                        respond(
                            content = searchResponseJson(3),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                )
            try {
                val names =
                    fixture.repo
                        .search(1)
                        .toList()
                        .flatMap { page -> page.repos.map { it.name } }
                assertEquals(listOf("app-1", "app-2"), names)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun cacheIsCredentialScopedAndInvalidatedWhenLoginStateChanges() =
        runBlocking {
            val searchCalls = AtomicInteger(0)
            val privateQueries = AtomicInteger(0)
            val tokenStore = MutableTokenStore(null)
            val fixture =
                createRepoWith(
                    tokenStore = tokenStore,
                    cacheDao = InMemoryCacheDao(),
                    githubHandler = { request ->
                        if (request.url.encodedPath.endsWith("/search/repositories")) {
                            searchCalls.incrementAndGet()
                            if (request.url.parameters["q"]
                                    .orEmpty()
                                    .contains("is:private")
                            ) {
                                privateQueries.incrementAndGet()
                            }
                            respond(
                                content = searchResponseJson(1),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        } else {
                            respond(
                                content = RELEASE_WITH_APK_RESPONSE,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    },
                )
            try {
                fixture.repo.search(1).toList()
                val afterFirst = searchCalls.get()
                fixture.repo.search(1).toList()
                assertEquals(afterFirst, searchCalls.get(), "public cache hit must not re-query")
                assertEquals(0, privateQueries.get())

                tokenStore.token = GithubDeviceTokenSuccessDto(accessToken = "token-a", tokenType = "bearer")
                fixture.repo.search(1).toList()
                assertTrue(searchCalls.get() > afterFirst)
                assertTrue(privateQueries.get() >= 1)

                tokenStore.token = null
                val beforeLogout = searchCalls.get()
                fixture.repo.search(1).toList()
                assertTrue(searchCalls.get() > beforeLogout, "logout must invalidate prior cache entries")
            } finally {
                fixture.close()
            }
        }

    @Test
    fun releaseCheckTimeoutDoesNotReportHardFailOrCacheNegativeResult() =
        runBlocking {
            val releaseCalls = AtomicInteger(0)
            val gateway = RecordingGateway()
            val fixture =
                createRepoWith(
                    tokenStore = MutableTokenStore(null),
                    gateway = gateway,
                    githubHandler = { request ->
                        if (request.url.encodedPath.endsWith("/search/repositories")) {
                            respond(
                                content = searchResponseJson(1),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        } else {
                            releaseCalls.incrementAndGet()
                            delay(5_500L)
                            respond(
                                content = RELEASE_WITH_APK_RESPONSE,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    },
                )
            try {
                assertFailsWith<ReleaseCheckTimeoutException> { fixture.repo.search(1).toList() }
                val verifySignals = gateway.signals.filter { it.first?.startsWith("search-verify:") == true }
                assertTrue(
                    verifySignals.none { it.second is AdapterSignal.HardFail },
                    "release-check timeout must not be reported as HardFail: $verifySignals",
                )
                assertFailsWith<ReleaseCheckTimeoutException> { fixture.repo.search(1).toList() }
                assertEquals(
                    2,
                    releaseCalls.get(),
                    "a timed-out release check must not write a negative cache entry",
                )
            } finally {
                fixture.close()
            }
        }

    @Test
    fun backend_http_200_empty_first_page_falls_back_to_github_search() =
        runBlocking {
            val backendCalls = AtomicInteger(0)
            val fixture =
                createRepoWith(
                    tokenStore = MutableTokenStore(null),
                    backendHandler = {
                        backendCalls.incrementAndGet()
                        respond(
                            content =
                                """{"items":[],"totalHits":0,"processingTimeMs":1,"passthroughAttempted":false}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                    githubHandler = { request ->
                        if (request.url.encodedPath.endsWith("/search/repositories")) {
                            respond(
                                content = searchResponseJson(1),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        } else {
                            respond(
                                content = RELEASE_WITH_APK_RESPONSE,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    },
                )
            try {
                val pages = fixture.repo.search(1).toList()
                assertEquals(1, backendCalls.get())
                assertTrue(
                    pages.any { page -> page.repos.any { repo -> repo.name == "app-0" } },
                    "empty backend first page must fall back to GitHub search: ${pages.map { it.repos.map { repo -> repo.name } }}",
                )
            } finally {
                fixture.close()
            }
        }

    private class SearchFixture(
        val repo: SearchRepositoryImpl,
        private val closeFn: suspend () -> Unit,
    ) {
        suspend fun close() = closeFn()
    }

    private class MutableTokenStore(
        var token: GithubDeviceTokenSuccessDto?,
    ) : TokenStore {
        override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = MutableStateFlow(token)

        override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = token

        override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = token

        override suspend fun save(token: GithubDeviceTokenSuccessDto) {
            this.token = token
        }

        override suspend fun clear() {
            token = null
        }

        override suspend fun isTokenExpired(): Boolean = false
    }

    private class RecordingGateway(
        @Volatile var refused: String? = null,
    ) : NetworkGateway {
        override val config = NetworkGatewayConfig()
        override val availabilitySignals = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        override val statusFlow =
            MutableStateFlow(
                zed.rainxch.core.domain.scheduling
                    .GatewayUiStatus(),
            )
        override val networkGeneration = 0L
        val admissions = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val signals = CopyOnWriteArrayList<Pair<String?, AdapterSignal>>()
        private var nextLeaseId = 1L

        override suspend fun admit(
            egress: NetworkEgress,
            context: NetworkAttemptContext,
        ): NetworkGateway.Admission {
            admissions += context.operationId to context.userInitiated
            if (context.operationId == refused) {
                return NetworkGateway.Admission.FailFast(FailureCode.CooldownActive, retryAfterMs = 9_000L)
            }
            val ctor = NetworkGateway.Lease::class.java.getDeclaredConstructor(Long::class.javaPrimitiveType)
            ctor.isAccessible = true
            return NetworkGateway.Admission.Grant(ctor.newInstance(nextLeaseId++))
        }

        override suspend fun release(lease: NetworkGateway.Lease) = Unit

        override suspend fun reportSignal(
            egress: NetworkEgress,
            signal: AdapterSignal,
            context: NetworkAttemptContext?,
        ) {
            signals += context?.operationId to signal
        }

        override suspend fun acquireAuthFreeze(
            scope: AuthFreezeLease.Scope,
            timeoutMs: Long,
        ): AuthFreezeLease = error("unused")

        override suspend fun onNetworkGenerationChanged() = Unit

        override suspend fun resetSoftState() = Unit

        override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = true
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
            if (entries[key]?.cachedAt == cachedAt) entries.remove(key)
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

    private class RepoFixture(
        val repo: SearchRepositoryImpl,
        private val closeFn: suspend () -> Unit,
    ) {
        suspend fun close() = closeFn()
    }

    private suspend fun createRepoWith(
        tokenStore: TokenStore,
        githubHandler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(
            io.ktor.client.request.HttpRequestData,
        ) -> io.ktor.client.request.HttpResponseData,
        cacheDao: CacheDao = EmptyCacheDao,
        gateway: NetworkGateway? = null,
        backendHandler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(
            io.ktor.client.request.HttpRequestData,
        ) -> io.ktor.client.request.HttpResponseData = { respond("unavailable", HttpStatusCode.ServiceUnavailable) },
        configureBackend: HttpClientConfig<*>.() -> Unit = {},
    ): RepoFixture {
        val githubMockClient =
            HttpClient(MockEngine(githubHandler)) {
                install(ContentNegotiation) {
                    json(Json { ignoreUnknownKeys = true })
                }
            }
        val backendMockClient = HttpClient(MockEngine(backendHandler), configureBackend)
        val hostTokenRepo = createNoOpHostTokenRepo()
        val clientProvider = GitHubClientProvider.fixed(githubMockClient)
        val backendClient = BackendApiClient.fixed(backendMockClient, tokenStore)
        val forgejoRegistry = ForgejoClientRegistry(MutableStateFlow(ProxyConfig.None), hostTokenRepo)
        val repo =
            SearchRepositoryImpl(
                clientProvider = clientProvider,
                backendApiClient = backendClient,
                cacheManager = CacheManager(cacheDao),
                forgejoClientRegistry = forgejoRegistry,
                tokenStore = tokenStore,
                gateway = gateway,
            )
        return RepoFixture(repo) {
            githubMockClient.close()
            backendMockClient.close()
            clientProvider.close()
            backendClient.close()
            forgejoRegistry.close()
        }
    }

    private suspend fun SearchRepositoryImpl.search(page: Int) =
        searchRepositories(
            query = "demo",
            platform = DiscoveryPlatform.Android,
            language = ProgrammingLanguage.All,
            sortBy = SortBy.BestMatch,
            sortOrder = SortOrder.Descending,
            page = page,
        )

    private fun searchResponseJson(count: Int): String =
        buildString {
            append("""{"total_count":""").append(count).append(""","incomplete_results":false,"items":[""")
            repeat(count) { index ->
                if (index > 0) append(',')
                append(
                    """
                    {
                      "id": ${1000 + index},
                      "name": "app-$index",
                      "full_name": "acme/app-$index",
                      "owner": {"id": 1, "login": "acme", "avatar_url": "https://example.invalid/a.png", "html_url": "https://github.com/acme"},
                      "description": "demo",
                      "default_branch": "main",
                      "stargazers_count": 100,
                      "forks_count": 5,
                      "open_issues_count": 1,
                      "language": "Kotlin",
                      "html_url": "https://github.com/acme/app-$index",
                      "releases_url": "https://api.github.com/repos/acme/app-$index/releases{/id}",
                      "updated_at": "2026-01-01T00:00:00Z"
                    }
                    """.trimIndent(),
                )
            }
            append("]}")
        }

    private fun createFixture(
        verifyStarted: CompletableDeferred<Unit>,
        verifyCancelled: CompletableDeferred<Boolean>,
    ): SearchFixture {
        val backendMockClient = HttpClient(MockEngine { respond("unavailable", HttpStatusCode.ServiceUnavailable) })
        val githubMockClient = createGithubMockClient(verifyStarted, verifyCancelled)
        val tokenStore = createSignedInTokenStore()
        val hostTokenRepo = createNoOpHostTokenRepo()
        val clientProvider = GitHubClientProvider.fixed(githubMockClient)
        val backendClient = BackendApiClient.fixed(backendMockClient, tokenStore)
        val forgejoRegistry = ForgejoClientRegistry(MutableStateFlow(ProxyConfig.None), hostTokenRepo)
        val repo =
            SearchRepositoryImpl(
                clientProvider = clientProvider,
                backendApiClient = backendClient,
                cacheManager = CacheManager(EmptyCacheDao),
                forgejoClientRegistry = forgejoRegistry,
                tokenStore = tokenStore,
                gateway = null,
            )
        return SearchFixture(repo) {
            githubMockClient.close()
            backendMockClient.close()
            clientProvider.close()
            backendClient.close()
            forgejoRegistry.close()
        }
    }

    private fun createGithubMockClient(
        verifyStarted: CompletableDeferred<Unit>,
        verifyCancelled: CompletableDeferred<Boolean>,
    ): HttpClient =
        HttpClient(
            MockEngine { request ->
                if (request.url.encodedPath.endsWith("/search/repositories")) {
                    respond(
                        content = SAMPLE_SEARCH_RESPONSE,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                } else {
                    verifyStarted.complete(Unit)
                    try {
                        delay(60_000L)
                    } catch (e: CancellationException) {
                        verifyCancelled.complete(true)
                        throw e
                    }
                    respond("[]", HttpStatusCode.OK)
                }
            },
        ) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }

    private fun createSignedInTokenStore(): TokenStore {
        val tokenDto = GithubDeviceTokenSuccessDto(accessToken = "tok", tokenType = "bearer", scope = "repo")
        return object : TokenStore {
            override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = MutableStateFlow(tokenDto)

            override suspend fun currentToken(): GithubDeviceTokenSuccessDto = tokenDto

            override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto = tokenDto

            override suspend fun save(token: GithubDeviceTokenSuccessDto) = Unit

            override suspend fun clear() = Unit

            override suspend fun isTokenExpired(): Boolean = false
        }
    }

    private fun createNoOpHostTokenRepo(): HostTokenRepository =
        object : HostTokenRepository {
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

    private companion object {
        const val EMPTY_INDEX_RESPONSE = """{"items":[],"totalHits":0,"processingTimeMs":1}"""

        val BACKEND_RELEASE_WITH_APK_RESPONSE =
            """
            [
              {
                "id": 1,
                "tag_name": "v1",
                "draft": false,
                "prerelease": false,
                "published_at": "2026-01-01T00:00:00Z",
                "html_url": "https://github.com/acme/app/releases/v1",
                "assets": [{"id": 1, "name": "app.apk", "size": 1, "browser_download_url": "https://example.invalid/app.apk"}]
              }
            ]
            """.trimIndent()

        val RELEASE_WITH_APK_RESPONSE =
            """
            [
              {
                "draft": false,
                "prerelease": false,
                "assets": [{"name": "app.apk"}],
                "published_at": "2026-01-01T00:00:00Z"
              }
            ]
            """.trimIndent()

        val SAMPLE_SEARCH_RESPONSE =
            """
            {
              "total_count": 1,
              "incomplete_results": false,
              "items": [
                {
                  "id": 999,
                  "name": "demo-app",
                  "full_name": "acme/demo-app",
                  "owner": {
                    "id": 1,
                    "login": "acme",
                    "avatar_url": "https://example.invalid/a.png",
                    "html_url": "https://github.com/acme"
                  },
                  "description": "demo",
                  "default_branch": "main",
                  "stargazers_count": 100,
                  "forks_count": 5,
                  "open_issues_count": 1,
                  "language": "Kotlin",
                  "html_url": "https://github.com/acme/demo-app",
                  "releases_url": "https://api.github.com/repos/acme/demo-app/releases{/id}",
                  "updated_at": "2026-01-01T00:00:00Z"
                }
              ]
            }
            """.trimIndent()
    }
}
