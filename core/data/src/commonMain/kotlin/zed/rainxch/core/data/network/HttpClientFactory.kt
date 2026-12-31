package zed.rainxch.core.data.network

import io.ktor.client.*
import io.ktor.client.call.body
import io.ktor.client.plugins.*
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.network.interceptor.HostTokenInterceptor
import zed.rainxch.core.data.network.interceptor.RateLimitInterceptor
import zed.rainxch.core.data.network.interceptor.UnauthorizedInterceptor
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.RateLimitRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import kotlin.coroutines.cancellation.CancellationException

expect fun createPlatformHttpClient(
    proxyConfig: ProxyConfig,
    maxRequests: Int? = null,
    maxRequestsPerHost: Int? = null,
    trustUserCertificates: Boolean = false,
): HttpClient

internal const val DEFAULT_USER_AGENT = "GithubStore/1.0 (KMP)"
internal const val GITHUB_API_VERSION_HEADER = "X-GitHub-Api-Version"
private const val GITHUB_SOCKET_TIMEOUT_MS = 30_000L
private const val GITHUB_REQUEST_TIMEOUT_MS = 120_000L
internal val OFFICIAL_GITHUB_HOSTS: Set<String> =
    setOf(
        "api.github.com",
        "github.com",
        "raw.githubusercontent.com",
    )

// Shared with parseStarredPage, so a page decodes the same way in both places.
internal val gitHubJson =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

fun createGitHubHttpClient(
    tokenStore: TokenStore,
    rateLimitRepository: RateLimitRepository,
    userSessionRepository: UserSessionRepository? = null,
    hostTokenRepository: HostTokenRepository? = null,
    proxyConfigFlow: StateFlow<ProxyConfig?>,
): HttpClient =
    createPlatformHttpClient(proxyConfigFlow)
        .config {
            configureGitHubClient(
                tokenStore = tokenStore,
                rateLimitRepository = rateLimitRepository,
                userSessionRepository = userSessionRepository,
                hostTokenRepository = hostTokenRepository,
            )
        }.also { it.installMirrorRewrite() }

internal fun createGitHubHttpClientForTesting(
    baseClient: HttpClient,
    tokenStore: TokenStore,
    rateLimitRepository: RateLimitRepository,
    userSessionRepository: UserSessionRepository? = null,
    hostTokenRepository: HostTokenRepository? = null,
): HttpClient =
    baseClient
        .config {
            configureGitHubClient(
                tokenStore = tokenStore,
                rateLimitRepository = rateLimitRepository,
                userSessionRepository = userSessionRepository,
                hostTokenRepository = hostTokenRepository,
            )
        }.also { it.installMirrorRewrite() }

// The GitHub client deliberately has no Ktor-level retries: one gateway admission must map to
// exactly one HTTP attempt, one request-window slot, and one reported adapter signal.
private fun HttpClientConfig<*>.configureGitHubClient(
    tokenStore: TokenStore,
    rateLimitRepository: RateLimitRepository,
    userSessionRepository: UserSessionRepository?,
    hostTokenRepository: HostTokenRepository?,
) {
    install(RateLimitInterceptor) {
        this.rateLimitRepository = rateLimitRepository
    }

    if (userSessionRepository != null) {
        install(UnauthorizedInterceptor) {
            this.userSessionRepository = userSessionRepository
        }
    }

    install(ContentNegotiation) {
        json(gitHubJson)
    }

    install(HttpTimeout) {
        requestTimeoutMillis = GITHUB_REQUEST_TIMEOUT_MS
        connectTimeoutMillis = 30_000
        socketTimeoutMillis = GITHUB_SOCKET_TIMEOUT_MS
    }

    install(HttpRedirect) {
        checkHttpMethod = false
    }

    if (hostTokenRepository != null) {
        install(HostTokenInterceptor) {
            repository = hostTokenRepository
        }
    }

    expectSuccess = false

    defaultRequest {
        val requestHost = url.host.lowercase()
        val isOfficialTarget = requestHost.isBlank() || requestHost in OFFICIAL_GITHUB_HOSTS
        url("https://api.github.com")
        header(HttpHeaders.Accept, "application/vnd.github+json")
        header(HttpHeaders.UserAgent, DEFAULT_USER_AGENT)

        if (isOfficialTarget) {
            header(GITHUB_API_VERSION_HEADER, "2022-11-28")
            val token =
                tokenStore
                    .blockingCurrentToken()
                    ?.accessToken
                    ?.trim()
                    .orEmpty()
            if (token.isNotEmpty()) {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }
    }
}

suspend inline fun <reified T> HttpClient.executeRequest(crossinline block: suspend HttpClient.() -> HttpResponse): Result<T> =
    try {
        val response = block()

        if (response.status.isSuccess()) {
            Result.success(response.body<T>())
        } else {
            val failure = HttpStatusException.fromResponse(response)
            val _ = runCatching { response.bodyAsChannel().cancel(null) }
            Result.failure(failure)
        }
    } catch (e: RateLimitException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
