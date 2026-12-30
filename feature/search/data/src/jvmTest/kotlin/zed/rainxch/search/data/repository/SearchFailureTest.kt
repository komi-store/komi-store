package zed.rainxch.search.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.retry
import io.ktor.client.request.HttpRequestPipeline
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.interceptor.RateLimitInterceptor
import zed.rainxch.core.data.repository.RateLimitRepositoryImpl
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.repository.PaginatedDiscoveryRepositories
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.RateLimitRepository
import zed.rainxch.domain.model.ProgrammingLanguage
import zed.rainxch.domain.model.SortBy
import zed.rainxch.domain.model.SortOrder
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class SearchFailureTest {
    @Test
    fun a_search_without_a_connection_fails() {
        assertFailsWith<IOException> { search { throw IOException("Unable to resolve host") } }
    }

    @Test
    fun a_search_without_matches_is_an_empty_page() {
        val page = search { respondJson(NO_MATCHES) }.single()

        assertEquals(emptyList(), page.repos)
        assertFalse(page.hasMore)
    }

    @Test
    fun private_matches_show_when_the_public_search_fails() {
        val pages = mutableListOf<PaginatedDiscoveryRepositories>()

        assertFailsWith<IOException> {
            search(token = TOKEN, pages = pages) { request ->
                if ("is:private" !in request.url.parameters["q"].orEmpty()) throw IOException("Unable to resolve host")
                respondJson(PRIVATE_MATCH)
            }
        }

        assertEquals(listOf("me/notes"), pages.single().repos.map { it.fullName })
        assertFalse(pages.single().hasMore)
    }

    @Test
    fun a_used_up_rate_limit_stays_a_rate_limit_error() {
        assertFailsWith<RateLimitException> {
            search {
                respondError(
                    status = HttpStatusCode.Forbidden,
                    headers =
                        headersOf(
                            "X-RateLimit-Limit" to listOf("10"),
                            "X-RateLimit-Remaining" to listOf("0"),
                            "X-RateLimit-Reset" to listOf("4102444800"),
                        ),
                )
            }
        }
    }

    private fun search(
        token: GithubDeviceTokenSuccessDto? = null,
        pages: MutableList<PaginatedDiscoveryRepositories> = mutableListOf(),
        gitHub: MockRequestHandler,
    ): List<PaginatedDiscoveryRepositories> =
        runBlocking {
            val offline = MutableStateFlow<ProxyConfig?>(ProxyConfig.Http(host = "127.0.0.1", port = closedPort()))
            val tokenStore = FakeTokenStore(token)
            val rateLimitRepository = RateLimitRepositoryImpl()
            val provider =
                GitHubClientProvider(
                    tokenStore = tokenStore,
                    rateLimitRepository = rateLimitRepository,
                    userSessionRepository = FakeUserSessionRepository(),
                    hostTokenRepository = FakeHostTokenRepository(),
                    proxyConfigFlow = offline,
                )
            provider.client.answerWith(gitHub, rateLimitRepository)
            val repository =
                SearchRepositoryImpl(
                    clientProvider = provider,
                    backendApiClient = BackendApiClient(offline, tokenStore),
                    cacheManager = CacheManager(EmptyCacheDao()),
                    forgejoClientRegistry = ForgejoClientRegistry(offline, FakeHostTokenRepository()),
                    tokenStore = tokenStore,
                    rateLimitRepository = rateLimitRepository,
                )

            repository
                .searchRepositories(
                    query = "notes",
                    platform = DiscoveryPlatform.All,
                    language = ProgrammingLanguage.All,
                    sortBy = SortBy.BestMatch,
                    sortOrder = SortOrder.Descending,
                    page = 1,
                ).toList(pages)
        }

    private fun HttpClient.answerWith(
        handler: MockRequestHandler,
        limits: RateLimitRepository,
    ) {
        val mock =
            HttpClient(MockEngine(handler)) {
                install(ContentNegotiation) { json(LENIENT_JSON) }
                install(RateLimitInterceptor) { rateLimitRepository = limits }
            }
        // The app's retries wait several seconds in real time.
        requestPipeline.intercept(HttpRequestPipeline.Before) { context.retry { noRetry() } }
        plugin(HttpSend).intercept { request -> mock.get(request.url.buildString()).call }
    }

    private fun closedPort(): Int = ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { it.localPort }

    private companion object {
        val LENIENT_JSON = Json { ignoreUnknownKeys = true }
        val TOKEN = GithubDeviceTokenSuccessDto(accessToken = "not-a-real-token", tokenType = "bearer")
        const val NO_MATCHES = """{"total_count":0,"items":[]}"""
        const val PRIVATE_MATCH = """
            {"total_count":1,"items":[{
              "id":1,"name":"notes","full_name":"me/notes","private":true,
              "owner":{"id":2,"login":"me","avatar_url":"","html_url":""},
              "default_branch":"main","html_url":"","releases_url":"","updated_at":"",
              "stargazers_count":0,"forks_count":0
            }]}
        """
    }
}

private fun MockRequestHandleScope.respondJson(body: String) =
    respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
