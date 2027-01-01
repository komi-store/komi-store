package zed.rainxch.devprofile.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.system.Platform
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeveloperRepositoriesReleaseCheckTest {
    @Test
    fun aRefusedReleaseCheckKeepsTheOtherReposAndIsReported() =
        runBlocking {
            withRepository(refused = setOf("beta")) { repository ->
                val loaded = repository.getDeveloperRepositories("acme").getOrThrow()
                val repos = loaded.repositories

                assertTrue(loaded.refusal is RateLimitException, "${loaded.refusal}")
                assertEquals(listOf("alpha", "beta"), repos.map { it.name })
                assertEquals(listOf(true, false), repos.map { it.hasInstallableAssets })
                assertEquals(listOf("v1", null), repos.map { it.latestVersion })
            }
        }

    @Test
    fun aReleaseCheckWithoutAnAnswerIsReported() =
        runBlocking {
            withRepository(unreachable = setOf("beta")) { repository ->
                val loaded = repository.getDeveloperRepositories("acme").getOrThrow()

                assertNotNull(loaded.refusal)
                assertEquals(listOf(true, false), loaded.repositories.map { it.hasInstallableAssets })
            }
        }

    @Test
    fun nothingIsReportedWhenEveryReleaseCheckGotAnAnswer() =
        runBlocking {
            withRepository(refused = emptySet()) { repository ->
                assertNull(repository.getDeveloperRepositories("acme").getOrThrow().refusal)
            }
        }

    @Test
    fun onlyTheLastUpdatedReposOfALargeOwnerAreChecked() =
        runBlocking {
            val names = (1..130).map { "repo$it" }
            withRepository(refused = emptySet(), names = names) { repository ->
                val repos = repository.getDeveloperRepositories("acme").getOrThrow().repositories

                assertEquals(names, repos.map { it.name })
                assertEquals(names.take(100), repos.filter { it.hasReleases }.map { it.name })
            }
        }

    private suspend fun withRepository(
        refused: Set<String> = emptySet(),
        unreachable: Set<String> = emptySet(),
        names: List<String> = listOf("alpha", "beta"),
        block: suspend (DeveloperProfileRepositoryImpl) -> Unit,
    ) {
        val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        val backendHttpClient =
            HttpClient(
                MockEngine { request ->
                    val path = request.url.encodedPath
                    when {
                        path.endsWith("users/acme/repos") -> {
                            val page = request.url.parameters["page"]!!.toInt()
                            val repos = names.mapIndexed { index, name -> repoJson(index + 1L, name) }
                            respond(repos.drop((page - 1) * 100).take(100).joinToString(",", "[", "]"), headers = jsonHeaders)
                        }

                        path.substringAfterLast('/') in refused -> {
                            respond("", HttpStatusCode.TooManyRequests)
                        }

                        path.substringAfterLast('/') in unreachable -> {
                            respond("", HttpStatusCode.ServiceUnavailable)
                        }

                        else -> {
                            respond("[$RELEASE_JSON]", headers = jsonHeaders)
                        }
                    }
                },
            ) {
                install(ContentNegotiation) {
                    json(Json { ignoreUnknownKeys = true })
                }
            }
        val githubHttpClient = HttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) })
        val clientProvider = GitHubClientProvider.fixed(githubHttpClient)
        val backendApiClient = BackendApiClient.fixed(backendHttpClient, SignedOutTokenStore)
        try {
            block(
                DeveloperProfileRepositoryImpl(
                    clientProvider = clientProvider,
                    backendApiClient = backendApiClient,
                    platform = Platform.ANDROID,
                    installedAppsRepository = proxyOf { emptyList<Any>() },
                    favouritesRepository = proxyOf { flowOf(emptyList<Any>()) },
                    logger = NoOpLogger,
                    tokenStore = SignedOutTokenStore,
                ),
            )
        } finally {
            clientProvider.close()
            backendApiClient.close()
            githubHttpClient.close()
            backendHttpClient.close()
        }
    }

    private fun repoJson(
        id: Long,
        name: String,
    ): String =
        """
        {
          "id": $id, "name": "$name", "full_name": "acme/$name",
          "owner": {"id": 1, "login": "acme", "avatar_url": "", "html_url": ""},
          "default_branch": "main", "html_url": "https://github.com/acme/$name",
          "stargazers_count": 1, "forks_count": 0, "releases_url": "", "updated_at": "2026-01-01T00:00:00Z"
        }
        """.trimIndent()

    private inline fun <reified T : Any> proxyOf(crossinline handler: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            handler(method.name)
        } as T

    private object SignedOutTokenStore : TokenStore {
        override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = flowOf(null)

        override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = null

        override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = null

        override suspend fun save(token: GithubDeviceTokenSuccessDto) = Unit

        override suspend fun clear() = Unit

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

    private companion object {
        const val RELEASE_JSON =
            """{"id": 1, "tag_name": "v1", "html_url": "", "assets": [""" +
                """{"id": 1, "name": "app.apk", "size": 1, "browser_download_url": ""}]}"""
    }
}
