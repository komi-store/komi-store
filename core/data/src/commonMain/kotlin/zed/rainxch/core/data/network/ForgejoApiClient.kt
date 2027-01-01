package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.retry
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.url
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.dto.ForgejoRepoNetworkModel
import zed.rainxch.core.data.dto.ForgejoSearchResponse
import zed.rainxch.core.data.dto.GithubReadmeResponseDto
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.network.interceptor.HostTokenInterceptor
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.RateLimitRepository

class ForgejoApiClient private constructor(
    private val baseUrl: String,
    private val client: HttpClient,
) {
    constructor(
        host: String,
        proxyConfig: ProxyConfig = ProxyConfig.System,
        hostTokenRepository: HostTokenRepository,
    ) : this(
        baseUrl = baseUrlFor(host),
        client = buildForgejoClient(baseUrlFor(host), proxyConfig, hostTokenRepository),
    )

    constructor(
        host: String,
        proxyConfigFlow: StateFlow<ProxyConfig?>,
        hostTokenRepository: HostTokenRepository,
    ) : this(
        baseUrl = baseUrlFor(host),
        client =
            createPlatformHttpClient(proxyConfigFlow).config {
                configureForgejoClient(baseUrlFor(host), hostTokenRepository)
            },
    )

    suspend fun getRepository(
        owner: String,
        repo: String,
    ): Result<ForgejoRepoNetworkModel> =
        client.executeRequest {
            get("$baseUrl/repos/$owner/$repo")
        }

    suspend fun getReleases(
        owner: String,
        repo: String,
        perPage: Int = 50,
        page: Int = 1,
        singleAttemptTimeoutMs: Long? = null,
    ): Result<List<ReleaseNetwork>> =
        client.getForgejoReleases("$baseUrl/repos/$owner/$repo/releases", perPage, page, singleAttemptTimeoutMs)

    suspend fun getLatestRelease(
        owner: String,
        repo: String,
    ): Result<ReleaseNetwork> =
        client.executeRequest {
            get("$baseUrl/repos/$owner/$repo/releases/latest")
        }

    suspend fun searchRepositories(
        query: String,
        page: Int = 1,
        limit: Int = 30,
        repeatOnFailure: Boolean = true,
    ): Result<ForgejoSearchResponse> =
        client.executeRequest {
            get("$baseUrl/repos/search") {
                if (!repeatOnFailure) retry { noRetry() }
                parameter("q", query)
                parameter("page", page)
                parameter("limit", limit)
            }
        }

    suspend fun getContentsFile(
        owner: String,
        repo: String,
        filepath: String,
        ref: String,
    ): Result<GithubReadmeResponseDto> =
        client.executeRequest {
            get("$baseUrl/repos/$owner/$repo/contents/$filepath") {
                parameter("ref", ref)
            }
        }

    suspend fun listContentsRoot(
        owner: String,
        repo: String,
        ref: String,
    ): Result<List<GithubReadmeResponseDto>> =
        client.executeRequest {
            get("$baseUrl/repos/$owner/$repo/contents") {
                parameter("ref", ref)
            }
        }

    fun close() {
        val _ = runCatching { client.close() }
    }

    companion object {
        private val JSON =
            Json {
                ignoreUnknownKeys = true
                isLenient = true
            }

        private fun baseUrlFor(host: String): String = "https://$host/api/v1"

        private fun buildForgejoClient(
            baseUrl: String,
            proxyConfig: ProxyConfig,
            hostTokenRepository: HostTokenRepository,
        ): HttpClient =
            createPlatformHttpClient(proxyConfig).config {
                configureForgejoClient(baseUrl, hostTokenRepository)
            }

        internal fun createForTesting(
            host: String,
            baseClient: HttpClient,
            hostTokenRepository: HostTokenRepository,
            @Suppress("UNUSED_PARAMETER") rateLimitRepository: RateLimitRepository? = null,
        ): ForgejoApiClient {
            val baseUrl = baseUrlFor(host)
            val configured =
                baseClient.config {
                    configureForgejoClient(baseUrl, hostTokenRepository)
                }
            return ForgejoApiClient(baseUrl = baseUrl, client = configured)
        }

        private fun HttpClientConfig<*>.configureForgejoClient(
            baseUrl: String,
            hostTokenRepository: HostTokenRepository,
        ) {
            install(ContentNegotiation) {
                json(JSON)
            }
            install(HttpTimeout) {
                requestTimeoutMillis = REQUEST_TIMEOUT_MS
                connectTimeoutMillis = CONNECT_TIMEOUT_MS
                socketTimeoutMillis = SOCKET_TIMEOUT_MS
            }
            // A forge has no second route the gateway could switch to, so reads are repeated here.
            install(HttpRequestRetry) {
                maxRetries = MAX_READ_RETRIES
                retryIf { request, response -> request.method == HttpMethod.Get && response.status.value in SERVER_ERRORS }
                retryOnExceptionIf { request, cause ->
                    request.method == HttpMethod.Get && GatewayNetworkRunner.isConnectivityError(cause)
                }
                exponentialDelay()
            }
            install(HttpRedirect) { checkHttpMethod = false }
            install(HostTokenInterceptor) { repository = hostTokenRepository }
            expectSuccess = false
            defaultRequest {
                url(baseUrl)
                header(HttpHeaders.Accept, "application/json")
                header(HttpHeaders.UserAgent, "GithubStore/1.0 (KMP)")
            }
        }

        private const val REQUEST_TIMEOUT_MS = 60_000L
        private const val CONNECT_TIMEOUT_MS = 30_000L
        private const val SOCKET_TIMEOUT_MS = 30_000L
        private const val MAX_READ_RETRIES = 3
        private val SERVER_ERRORS = 500..599
    }
}

// Forgejo answers 404 when a repo has its releases turned off, and also when the repo is gone or private.
internal suspend fun HttpClient.getForgejoReleases(
    url: String,
    perPage: Int,
    page: Int,
    singleAttemptTimeoutMs: Long? = null,
): Result<List<ReleaseNetwork>> {
    var isMissing = false
    val releases =
        executeRequest<List<ReleaseNetwork>> {
            get(url) {
                if (singleAttemptTimeoutMs != null) {
                    retry { noRetry() }
                    timeout { requestTimeoutMillis = singleAttemptTimeoutMs }
                }
                parameter("limit", perPage)
                parameter("page", page)
            }.also { isMissing = it.status == HttpStatusCode.NotFound }
        }
    return if (isMissing) Result.success(emptyList()) else releases
}
