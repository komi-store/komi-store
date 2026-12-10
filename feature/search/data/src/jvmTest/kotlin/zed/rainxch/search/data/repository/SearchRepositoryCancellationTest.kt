package zed.rainxch.search.data.repository

import io.ktor.client.HttpClient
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
import kotlinx.coroutines.flow.emptyFlow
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
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.TokenValidation
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.RateLimitRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.domain.model.ProgrammingLanguage
import zed.rainxch.domain.model.SortBy
import zed.rainxch.domain.model.SortOrder
import kotlin.test.Test
import kotlin.test.assertFailsWith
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

    private class SearchFixture(
        val repo: SearchRepositoryImpl,
        private val closeFn: suspend () -> Unit,
    ) {
        suspend fun close() = closeFn()
    }

    private fun createFixture(
        verifyStarted: CompletableDeferred<Unit>,
        verifyCancelled: CompletableDeferred<Boolean>,
    ): SearchFixture {
        val backendMockClient = HttpClient(MockEngine { respond("unavailable", HttpStatusCode.ServiceUnavailable) })
        val githubMockClient = createGithubMockClient(verifyStarted, verifyCancelled)
        val tokenStore = createSignedInTokenStore()
        val hostTokenRepo = createNoOpHostTokenRepo()
        val clientProvider = createClientProvider(tokenStore, hostTokenRepo)
        val backendClient = BackendApiClient(MutableStateFlow(ProxyConfig.None), tokenStore)
        val forgejoRegistry = ForgejoClientRegistry(MutableStateFlow(ProxyConfig.None), hostTokenRepo)
        replaceField(clientProvider, "currentClient", githubMockClient)
        replaceField(backendClient, "httpClient", backendMockClient)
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

    private fun replaceField(
        target: Any,
        fieldName: String,
        replacement: HttpClient,
    ) {
        val field = target::class.java.getDeclaredField(fieldName)
        field.isAccessible = true
        (field.get(target) as HttpClient).close()
        field.set(target, replacement)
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

    private fun createClientProvider(
        tokenStore: TokenStore,
        hostTokenRepo: HostTokenRepository,
    ): GitHubClientProvider =
        GitHubClientProvider(
            tokenStore = tokenStore,
            rateLimitRepository =
                object : RateLimitRepository {
                    override val rateLimitState = MutableStateFlow<RateLimitInfo?>(null)
                    override val rateLimitExhaustedEvent = MutableSharedFlow<RateLimitInfo>()

                    override fun updateRateLimit(
                        rateLimitInfo: RateLimitInfo?,
                        notifyExhausted: Boolean,
                    ) = Unit

                    override fun getCurrentRateLimit(): RateLimitInfo? = null

                    override fun isCurrentlyLimited(): Boolean = false

                    override fun clear() = Unit
                },
            userSessionRepository =
                object : UserSessionRepository {
                    override fun isUserLoggedIn(): Flow<Boolean> = MutableStateFlow(true)

                    override fun getUser(): Flow<UserProfile?> = MutableStateFlow(null)

                    override suspend fun isCurrentlyUserLoggedIn(): Boolean = true

                    override val lastKnownSession: SessionSnapshot? = null

                    override suspend fun primeSession() = Unit

                    override fun clearLastKnownSession() = Unit

                    override val sessionExpiredEvent = MutableSharedFlow<Unit>()

                    override suspend fun notifySessionExpired(tokenKey: String?) = Unit

                    override suspend fun notifyRequestSucceeded(tokenKey: String?) = Unit

                    override suspend fun logout() = Unit
                },
            hostTokenRepository = hostTokenRepo,
            proxyConfigFlow = MutableStateFlow(ProxyConfig.None),
        )

    private companion object {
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
