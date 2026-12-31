package zed.rainxch.details.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.cache.CacheManager.CacheTtl.README
import zed.rainxch.core.data.cache.CacheManager.CacheTtl.RELEASES
import zed.rainxch.core.data.cache.CacheManager.CacheTtl.REPO_DETAILS
import zed.rainxch.core.data.cache.CacheManager.CacheTtl.REPO_STATS
import zed.rainxch.core.data.cache.CacheManager.CacheTtl.USER_PROFILE
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.BackendRepoResponse
import zed.rainxch.core.data.dto.GithubReadmeResponseDto
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.dto.RepoByIdNetwork
import zed.rainxch.core.data.dto.RepoInfoNetwork
import zed.rainxch.core.data.dto.UserProfileNetwork
import zed.rainxch.core.data.mappers.toDomain
import zed.rainxch.core.data.mappers.toSummary
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.BackendException
import zed.rainxch.core.data.network.GatewayRefusedException
import zed.rainxch.core.data.network.GatewaySwitchHopException
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.NO_MIRROR_REWRITE
import zed.rainxch.core.data.network.RateLimitedException
import zed.rainxch.core.data.network.executeRequest
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.services.LocalizationManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUserProfile
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.details.data.dto.AttestationsResponse
import zed.rainxch.details.data.utils.ReadmeLocalizationHelper
import zed.rainxch.details.data.utils.preprocessMarkdown
import zed.rainxch.details.domain.model.CachedReleases
import zed.rainxch.details.domain.model.RepoStats
import zed.rainxch.details.domain.model.WindowsZip
import zed.rainxch.details.domain.repository.DetailsRepository
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import zed.rainxch.core.data.network.shouldFallbackToGithubOrRethrow as sharedShouldFallback

@Suppress("LongParameterList")
class DetailsRepositoryImpl internal constructor(
    private val httpClientProvider: () -> HttpClient,
    private val backendApiClient: BackendApiClient?,
    private val localizationManager: LocalizationManager,
    private val logger: KomiStoreLogger,
    private val cacheManager: CacheManager,
    private val forgejoClientRegistry: zed.rainxch.core.data.network.ForgejoClientRegistry?,
    private val tokenStore: TokenStore,
    gateway: NetworkGateway? = null,
    monotonicNowMs: (() -> Long)? = null,
    private val backendLatestFetcher: (suspend (owner: String, repo: String) -> Result<ReleaseNetwork>)? =
        backendApiClient?.let { client -> { owner, repo -> client.getLatestRelease(owner, repo) } },
    private val backendReleasesFetcher: (suspend (owner: String, repo: String, perPage: Int) -> Result<List<ReleaseNetwork>>)? =
        backendApiClient?.let { client -> { owner, repo, perPage -> client.getReleases(owner, repo, page = 1, perPage = perPage) } },
    private val markdownPreprocessor: (markdown: String, baseUrl: String, linkBaseUrl: String) -> String = ::preprocessMarkdown,
) : DetailsRepository {
    constructor(
        clientProvider: GitHubClientProvider,
        backendApiClient: BackendApiClient,
        localizationManager: LocalizationManager,
        logger: KomiStoreLogger,
        cacheManager: CacheManager,
        forgejoClientRegistry: zed.rainxch.core.data.network.ForgejoClientRegistry,
        tokenStore: TokenStore,
        gateway: NetworkGateway? = null,
        monotonicNowMs: (() -> Long)? = null,
    ) : this(
        httpClientProvider = { clientProvider.client },
        backendApiClient = backendApiClient,
        localizationManager = localizationManager,
        logger = logger,
        cacheManager = cacheManager,
        forgejoClientRegistry = forgejoClientRegistry,
        tokenStore = tokenStore,
        gateway = gateway,
        monotonicNowMs = monotonicNowMs,
    )

    private val httpClient: HttpClient get() = httpClientProvider()
    private val gw = DetailsGatewayHelper(gateway, monotonicNowMs)
    private val forgejoReleasesInFlight = mutableMapOf<String, CompletableDeferred<List<GithubRelease>>>()
    private val forgejoReleasesMutex = Mutex()

    private fun requireBackendClient(): BackendApiClient =
        checkNotNull(backendApiClient) { "BackendApiClient is required for backend repository calls" }

    private fun requireForgejoRegistry(): zed.rainxch.core.data.network.ForgejoClientRegistry =
        checkNotNull(forgejoClientRegistry) { "ForgejoClientRegistry is required for Forgejo repository calls" }

    private suspend fun isSignedIn(): Boolean =
        try {
            tokenStore
                .currentToken()
                ?.accessToken
                ?.trim()
                ?.isNotEmpty() == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    @Serializable
    private data class CachedReadme(
        val content: String,
        val languageCode: String?,
        val path: String,
    )

    private val readmeHelper = ReadmeLocalizationHelper(localizationManager)

    private fun shouldFallbackToGithubOrRethrow(
        cause: Throwable,
        isSignedIn: Boolean,
    ): Boolean = sharedShouldFallback(cause, isSignedIn)

    private fun BackendRepoResponse.toBackendSummary(): GithubRepoSummary = toSummary()

    override suspend fun getRepositoryById(id: Long): GithubRepoSummary {
        val cacheKey = "details:repo_id:$id"

        cacheManager.get<GithubRepoSummary>(cacheKey)?.let { cached ->
            logger.debug("Cache hit for repo id=$id")
            return cached
        }

        return try {
            val signedIn = isSignedIn()
            val result =
                gw
                    .github("details-repo-id:$id", isSignedIn = signedIn) {
                        httpClient.executeRequest<RepoByIdNetwork> {
                            get("/repositories/$id") {
                                header(HttpHeaders.Accept, "application/vnd.github+json")
                            }
                        }
                    }.getOrThrow()
                    .toDetailsGithubRepoSummary()
            cacheManager.put(cacheKey, result, REPO_DETAILS)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            cacheManager.getStale<GithubRepoSummary>(cacheKey)?.let { stale ->
                logger.debug("Network error, using stale cache for repo id=$id")
                return stale
            }
            throw e
        }
    }

    override suspend fun getRepositoryByOwnerAndName(
        owner: String,
        name: String,
        sourceHost: String?,
    ): GithubRepoSummary {
        if (sourceHost != null) return getForgejoRepository(owner, name, sourceHost)
        val cacheKey = "details:repo:$owner/$name"

        cacheManager.get<GithubRepoSummary>(cacheKey)?.let { cached ->
            logger.debug("Cache hit for repo $owner/$name")
            return cached
        }

        val signedIn = isSignedIn()
        val backendResult = gw.backend("details-repo:$owner/$name", hasNextHop = signedIn) { requireBackendClient().getRepo(owner, name) }
        backendResult.fold(
            onSuccess = { backendRepo ->
                logger.debug("Backend hit for repo $owner/$name")
                val result = backendRepo.toBackendSummary()
                cacheManager.put(cacheKey, result, REPO_DETAILS)
                return result
            },
            onFailure = { e ->
                if (!shouldFallbackToGithubOrRethrow(e, signedIn)) {
                    cacheManager.getStale<GithubRepoSummary>(cacheKey)?.let { stale ->
                        logger.debug("Backend 4xx for $owner/$name, serving stale cache")
                        return stale
                    }
                    throw e
                }
                logger.debug("Backend infra error for $owner/$name (${e.message}), falling back to GitHub")
            },
        )

        return try {
            val result =
                gw
                    .github("details-repo-gh:$owner/$name", isSignedIn = signedIn) {
                        httpClient.executeRequest<RepoByIdNetwork> {
                            get("/repos/$owner/$name") {
                                header(HttpHeaders.Accept, "application/vnd.github+json")
                            }
                        }
                    }.getOrThrow()
                    .toDetailsGithubRepoSummary()

            cacheManager.put(cacheKey, result, REPO_DETAILS)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            cacheManager.getStale<GithubRepoSummary>(cacheKey)?.let { stale ->
                logger.debug("Network error, using stale cache for $owner/$name")
                return stale
            }
            throw e
        }
    }

    override suspend fun refreshRepository(
        owner: String,
        name: String,
    ): GithubRepoSummary {
        val repoKey = "$owner/$name".lowercase()
        gw.refreshGate.checkAllowed(repoKey)
        var cancelled = false
        return try {
            val outcome =
                gw.backend("details-refresh:$owner/$name", userInitiated = true) {
                    requireBackendClient().refreshRepo(owner, name)
                }
            outcome.exceptionOrNull()?.let { throw it.toDetailsRefreshException() }
            val backendRepo = outcome.getOrThrow()
            val result = backendRepo.toBackendSummary()
            cacheManager.put("details:repo:$owner/$name", result, REPO_DETAILS)
            cacheManager.invalidate("details:repo_id:${result.id}")
            cacheManager.invalidate("details:stats:v3:$owner/$name")
            cacheManager.invalidate("details:latest_release:$owner/$name")
            cacheManager.invalidate("details:releases:$owner/$name")
            result
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } finally {
            if (!cancelled) {
                gw.refreshGate.recordTerminal(repoKey)
            }
        }
    }

    override suspend fun getLatestPublishedRelease(
        owner: String,
        repo: String,
        defaultBranch: String,
        sourceHost: String?,
    ): GithubRelease? {
        if (sourceHost != null) {
            return getForgejoAllReleases(owner, repo, sourceHost)
                .firstOrNull { !it.isPrerelease }
        }
        val cacheKey = "details:latest_release:$owner/$repo"

        cacheManager.get<GithubRelease>(cacheKey)?.let { cached ->
            logger.debug("Cache hit for latest release $owner/$repo")
            return cached
        }

        return try {
            val signedIn = isSignedIn()
            val latest = resolveLatestPublishedNetworkRelease(owner, repo, signedIn) ?: return null

            // Only the single selected release gets its markdown body preprocessed.
            val result =
                latest
                    .copy(
                        body = processReleaseBody(latest.body, owner, repo, defaultBranch),
                    ).toDomain()

            cacheManager.put(cacheKey, result, RELEASES)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            cacheManager.getStale<GithubRelease>(cacheKey)?.let { stale ->
                logger.debug("Network error, using stale cache for latest release $owner/$repo")
                return stale
            }
            throw e
        }
    }

    @Suppress("ReturnCount")
    private suspend fun resolveLatestPublishedNetworkRelease(
        owner: String,
        repo: String,
        signedIn: Boolean,
    ): ReleaseNetwork? {
        if (backendLatestFetcher != null) {
            val backendOutcome = fetchLatestFromBackend(owner, repo, signedIn)
            if (backendOutcome.handled) return backendOutcome.release
            if (!signedIn) return null
        }
        return fetchLatestFromGithub(owner, repo, signedIn)
    }

    private data class BackendLatestOutcome(
        val handled: Boolean,
        val release: ReleaseNetwork? = null,
    )

    @Suppress("ReturnCount")
    private suspend fun fetchLatestFromBackend(
        owner: String,
        repo: String,
        signedIn: Boolean,
    ): BackendLatestOutcome {
        val probe = probeBackendLatestRelease(owner, repo, signedIn) ?: return BackendLatestOutcome(handled = false)
        return when (probe) {
            is LatestReleaseProbe.Published -> {
                BackendLatestOutcome(handled = true, release = probe.release)
            }

            LatestReleaseProbe.NotPublished, LatestReleaseProbe.Unsupported -> {
                logger.debug("Backend /releases/latest fallback for $owner/$repo ($probe), reading list")
                readLatestFromBackendList(owner, repo, signedIn)
            }
        }
    }

    @Suppress("ThrowsCount")
    private suspend fun probeBackendLatestRelease(
        owner: String,
        repo: String,
        signedIn: Boolean,
    ): LatestReleaseProbe? {
        val fetcher = backendLatestFetcher ?: return null
        return try {
            gw.backendProbe(
                operationId = "details-latest-be:$owner/$repo",
                hasNextHop = signedIn,
                classifyResult = ::classifyLatestReleaseProbeSignal,
            ) {
                val result = fetcher(owner, repo)
                classifyBackendLatestResult(result)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RateLimitException) {
            throw e
        } catch (e: GatewayAccessDeniedException) {
            throw e
        } catch (e: GatewaySwitchHopException) {
            if (!signedIn) throw e
            logger.debug("Backend latest release switching hop for $owner/$repo: ${e.reason}")
            null
        } catch (e: GatewayRefusedException) {
            if (!signedIn) throw e
            logger.debug("Backend latest release refused by gateway for $owner/$repo: ${e.reason}")
            null
        }
    }

    private fun classifyBackendLatestResult(result: Result<ReleaseNetwork>): LatestReleaseProbe? {
        val release = result.getOrNull()
        if (result.isSuccess) {
            return classifyLatestReleaseProbe(HttpStatusCode.OK, release)
        }
        return when (val error = result.exceptionOrNull()) {
            is RateLimitException -> {
                throw error
            }

            is RateLimitedException -> {
                throw RateLimitException(
                    rateLimitInfo =
                        RateLimitInfo(
                            remaining = 0,
                            limit = 0,
                            resetTimestamp = 0L,
                            retryAfterSeconds = error.retryAfterSeconds,
                            resource = "backend",
                        ),
                )
            }

            is BackendException -> {
                if (error.statusCode in HTTP_SERVER_ERROR_MIN..HTTP_SERVER_ERROR_MAX) {
                    null
                } else {
                    classifyLatestReleaseProbe(HttpStatusCode.fromValue(error.statusCode), null)
                }
            }

            is SerializationException -> {
                LatestReleaseProbe.Unsupported
            }

            else -> {
                null
            }
        }
    }

    private suspend fun readLatestFromBackendList(
        owner: String,
        repo: String,
        signedIn: Boolean,
    ): BackendLatestOutcome {
        val listFetcher = backendReleasesFetcher ?: return BackendLatestOutcome(handled = false)
        val result =
            gw.backend(
                operationId = "details-latest-be-list:$owner/$repo",
                hasNextHop = signedIn,
            ) {
                listFetcher(owner, repo, LATEST_LIST_PAGE_SIZE)
            }
        val releases = result.getOrNull()
        return if (releases != null) {
            BackendLatestOutcome(handled = true, release = selectLatestPublishedRelease(releases))
        } else {
            val error = result.exceptionOrNull()
            if (error is RateLimitException) throw error
            BackendLatestOutcome(handled = !shouldFallbackToGithubOrRethrow(error ?: Exception("backend list failed"), signedIn))
        }
    }

    private suspend fun fetchLatestFromGithub(
        owner: String,
        repo: String,
        signedIn: Boolean,
    ): ReleaseNetwork? {
        val probe = probeGithubLatestRelease(owner, repo, signedIn) ?: return null
        return when (probe) {
            is LatestReleaseProbe.Published -> {
                probe.release
            }

            LatestReleaseProbe.NotPublished -> {
                logger.debug("No published release at /releases/latest for $owner/$repo, reading the release list")
                readLatestReleaseFromGithubList(owner, repo, signedIn)
            }

            LatestReleaseProbe.Unsupported -> {
                logger.debug("Latest release endpoint unusable for $owner/$repo, reading the release list")
                readLatestReleaseFromGithubList(owner, repo, signedIn)
            }
        }
    }

    private suspend fun probeGithubLatestRelease(
        owner: String,
        repo: String,
        signedIn: Boolean,
    ): LatestReleaseProbe? =
        gw.githubProbe(
            operationId = "details-latest:$owner/$repo",
            isSignedIn = signedIn,
            classifyResult = ::classifyLatestReleaseProbeSignal,
        ) {
            executeGithubLatestProbe(owner, repo)
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun executeGithubLatestProbe(
        owner: String,
        repo: String,
    ): LatestReleaseProbe? {
        val response =
            try {
                httpClient.get("/repos/$owner/$repo/releases/latest") {
                    header(HttpHeaders.Accept, "application/vnd.github+json")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RateLimitException) {
                throw e
            } catch (e: Exception) {
                logger.debug("Latest release transport failure for $owner/$repo: ${e.message}")
                return null
            }
        throwIfGithubRateLimited(response)
        val decoded = if (response.status.isSuccess()) decodeLatestReleaseBody(response, owner, repo) else null
        return classifyLatestReleaseProbe(response.status, decoded)
    }

    private fun throwIfGithubRateLimited(response: HttpResponse) {
        val remaining = response.headers["X-RateLimit-Remaining"]?.toIntOrNull()
        val retryAfter = response.headers[HttpHeaders.RetryAfter]?.toLongOrNull()
        val isRateLimited =
            response.status == HttpStatusCode.TooManyRequests ||
                (response.status == HttpStatusCode.Forbidden && (remaining == 0 || retryAfter != null))
        if (isRateLimited) {
            throw RateLimitException(
                rateLimitInfo =
                    RateLimitInfo(
                        remaining = remaining ?: 0,
                        limit = response.headers["X-RateLimit-Limit"]?.toIntOrNull() ?: 60,
                        resetTimestamp = response.headers["X-RateLimit-Reset"]?.toLongOrNull() ?: 0L,
                        retryAfterSeconds = retryAfter,
                        resource = "core",
                        serverDateHeader = response.headers[HttpHeaders.Date],
                    ),
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun decodeLatestReleaseBody(
        response: HttpResponse,
        owner: String,
        repo: String,
    ): ReleaseNetwork? =
        try {
            response.body<ReleaseNetwork>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RateLimitException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Unreadable /releases/latest body for $owner/$repo: ${e.message}")
            null
        }

    private suspend fun readLatestReleaseFromGithubList(
        owner: String,
        repo: String,
        signedIn: Boolean,
    ): ReleaseNetwork? {
        val releases =
            gw
                .github("details-latest-list:$owner/$repo", isSignedIn = signedIn) {
                    httpClient.executeRequest<List<ReleaseNetwork>> {
                        get("/repos/$owner/$repo/releases") {
                            header(HttpHeaders.Accept, "application/vnd.github+json")
                            parameter("per_page", LATEST_LIST_PAGE_SIZE)
                        }
                    }
                }.getOrNull() ?: return null
        return selectLatestPublishedRelease(releases)
    }

    override suspend fun getWindowsZip(
        owner: String,
        repo: String,
    ): Result<WindowsZip?> =
        gw
            .backend("details-windows-zip:$owner/$repo", demand = TaskDemand.NormalProgress) {
                requireBackendClient().getWindowsPackage(owner, repo)
            }.mapCatching { answer ->
                check(answer.checked || answer.windowsPackage != null) { "The server is still opening the files" }
                answer.windowsPackage?.tag?.let { WindowsZip(it, answer.files) }
            }

    override suspend fun getCachedReleases(
        owner: String,
        repo: String,
        sourceHost: String?,
    ): CachedReleases? {
        if (sourceHost != null) return null
        val cacheKey = "details:releases:$owner/$repo"
        val cached = cacheManager.get<List<GithubRelease>>(cacheKey)?.takeIf { it.isNotEmpty() }
        val cachedAt = cacheManager.getCachedAt(cacheKey)
        return if (cached != null && cachedAt != null) CachedReleases(cached, cachedAt) else null
    }

    private data class ReleaseReadRequest(
        val owner: String,
        val repo: String,
        val defaultBranch: String,
        val cacheKey: String,
        val allowStale: Boolean,
        val userInitiated: Boolean = false,
        val signedIn: Boolean? = null,
    )

    override suspend fun getAllReleases(
        owner: String,
        repo: String,
        defaultBranch: String,
        sourceHost: String?,
        bypassCache: Boolean,
        allowStale: Boolean,
        preferDirectSource: Boolean,
    ): List<GithubRelease> {
        if (sourceHost != null) return getForgejoAllReleases(owner, repo, sourceHost, bypassCache, allowStale)
        val cacheKey = "details:releases:$owner/$repo"
        val cached =
            if (!bypassCache) {
                cacheManager.get<List<GithubRelease>>(cacheKey)?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
        if (cached != null) {
            logger.debug("Cache hit for all releases $owner/$repo: ${cached.size} releases")
            return cached
        }

        val req =
            ReleaseReadRequest(
                owner = owner,
                repo = repo,
                defaultBranch = defaultBranch,
                cacheKey = cacheKey,
                allowStale = allowStale,
                userInitiated = bypassCache || preferDirectSource,
                signedIn = isSignedIn(),
            )
        return fetchAllReleasesWithFallback(req, preferDirectSource)
    }

    private suspend fun fetchAllReleasesWithFallback(
        req: ReleaseReadRequest,
        preferDirectSource: Boolean,
    ): List<GithubRelease> {
        var directDenied: GatewayAccessDeniedException? = null
        if (preferDirectSource) {
            val directAttempt = tryDirectReleasesRead(req)
            if (directAttempt.releases.isNotEmpty()) return directAttempt.releases
            directDenied = directAttempt.denied
        }

        val backendResult =
            gw.backend(
                operationId = "details-releases:${req.owner}/${req.repo}",
                userInitiated = req.userInitiated,
                hasNextHop = req.signedIn == true && !preferDirectSource,
            ) {
                requireBackendClient().getReleases(req.owner, req.repo)
            }
        return if (backendResult.isSuccess) {
            resolveBackendReleases(req, backendResult.getOrThrow(), preferDirectSource)
        } else {
            resolveBackendReleasesFailure(
                req = req,
                error = backendResult.exceptionOrNull() ?: IllegalStateException("backend failed"),
                triedDirect = preferDirectSource,
                directDenied = directDenied,
            )
        }
    }

    private data class DirectReadAttempt(
        val releases: List<GithubRelease> = emptyList(),
        val denied: GatewayAccessDeniedException? = null,
    )

    private suspend fun tryDirectReleasesRead(req: ReleaseReadRequest): DirectReadAttempt =
        try {
            DirectReadAttempt(releases = readReleasesFromGitHub(req.copy(allowStale = false)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: GatewayAccessDeniedException) {
            DirectReadAttempt(denied = e)
        } catch (t: Throwable) {
            logger.debug("Direct releases read failed for ${req.owner}/${req.repo} (${t.message}), trying the backend")
            DirectReadAttempt()
        }

    private suspend fun resolveBackendReleases(
        req: ReleaseReadRequest,
        releases: List<ReleaseNetwork>,
        triedDirect: Boolean,
    ): List<GithubRelease> {
        val result = mapReleaseList(releases, req.owner, req.repo, req.defaultBranch)
        if (result.isNotEmpty()) {
            cacheManager.put(req.cacheKey, result, RELEASES)
            return result
        }
        return if (triedDirect) result else readDirectWhenBackendEmpty(req)
    }

    private suspend fun resolveBackendReleasesFailure(
        req: ReleaseReadRequest,
        error: Throwable,
        triedDirect: Boolean,
        directDenied: GatewayAccessDeniedException?,
    ): List<GithubRelease> {
        val shouldFallback = shouldFallbackToGithubOrRethrow(error, req.signedIn == true) && !triedDirect
        if (shouldFallback) {
            logger.debug("Backend infra error for releases ${req.owner}/${req.repo} (${error.message}), falling back to GitHub")
            return readReleasesFromGitHub(req)
        }
        val stale = if (req.allowStale) cacheManager.getStale<List<GithubRelease>>(req.cacheKey) else null
        return stale ?: throw (directDenied ?: error)
    }

    private fun mapReleaseList(
        releases: List<ReleaseNetwork>,
        owner: String,
        repo: String,
        defaultBranch: String,
    ): List<GithubRelease> =
        releases
            .filter { it.draft != true }
            .map { release ->
                release
                    .copy(body = processReleaseBody(release.body, owner, repo, defaultBranch))
                    .toDomain()
            }.sortedByDescending { it.publishedAt }

    // Only a rate limit fails this read. Any other host failure, such as a blocked api.github.com, keeps the backend's empty answer.
    private suspend fun readDirectWhenBackendEmpty(req: ReleaseReadRequest): List<GithubRelease> =
        try {
            readReleasesFromGitHub(req)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RateLimitException) {
            throw e
        } catch (t: Throwable) {
            logger.debug("Direct releases read failed for empty backend ${req.owner}/${req.repo}: ${t.message}")
            emptyList()
        }

    private suspend fun readReleasesFromGitHub(req: ReleaseReadRequest): List<GithubRelease> =
        try {
            val releases =
                gw
                    .github("details-releases-gh:${req.owner}/${req.repo}", userInitiated = req.userInitiated, isSignedIn = req.signedIn) {
                        httpClient.executeRequest<List<ReleaseNetwork>> {
                            get("/repos/${req.owner}/${req.repo}/releases") {
                                header(HttpHeaders.Accept, "application/vnd.github+json")
                                parameter("per_page", 30)
                            }
                        }
                    }.getOrThrow()

            val result = mapReleaseList(releases, req.owner, req.repo, req.defaultBranch)
            if (result.isNotEmpty()) {
                cacheManager.put(req.cacheKey, result, RELEASES)
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: SerializationException) {
            logger.error("Failed to parse releases for ${req.owner}/${req.repo}: ${e.message}", e)
            fallbackStaleReleasesOrThrow(req, e)
        } catch (e: Exception) {
            fallbackStaleReleasesOrThrow(req, e)
        }

    private suspend fun fallbackStaleReleasesOrThrow(
        req: ReleaseReadRequest,
        error: Exception,
    ): List<GithubRelease> {
        val stale = if (req.allowStale) cacheManager.getStale<List<GithubRelease>>(req.cacheKey) else null
        return stale ?: throw error
    }

    private fun processReleaseBody(
        body: String?,
        owner: String,
        repo: String,
        defaultBranch: String,
    ): String? =
        body
            ?.replace("\r\n", "\n")
            ?.let { rawMarkdown ->
                markdownPreprocessor(
                    rawMarkdown,
                    "https://raw.githubusercontent.com/$owner/$repo/$defaultBranch/",
                    "https://github.com/$owner/$repo/blob/$defaultBranch/",
                )
            }

    @Suppress("LongMethod", "ReturnCount")
    override suspend fun getReadme(
        owner: String,
        repo: String,
        defaultBranch: String,
        sourceHost: String?,
    ): Triple<String, String?, String>? {
        if (sourceHost != null) return getForgejoReadme(owner, repo, defaultBranch, sourceHost)

        val cacheKey = "details:readme:v4:$owner/$repo"

        cacheManager.get<CachedReadme>(cacheKey)?.let { cached ->
            logger.debug("Cache hit for readme $owner/$repo")
            return Triple(cached.content, cached.languageCode, cached.path)
        }

        try {
            val backendResult =
                gw.backend("details-readme:$owner/$repo", demand = TaskDemand.NormalProgress, hasNextHop = true) {
                    requireBackendClient().getReadme(owner, repo)
                }
            backendResult.fold(
                onSuccess = { dto ->
                    val processed = processReadmeFromBackend(dto, owner, repo, defaultBranch)
                    if (processed != null) {
                        cacheManager.put(
                            cacheKey,
                            CachedReadme(
                                content = processed.first,
                                languageCode = processed.second,
                                path = processed.third,
                            ),
                            README,
                        )
                        return processed
                    }

                    logger.debug("Backend readme decode failed for $owner/$repo, falling back to raw URL")
                },
                onFailure = { e ->
                    // The second hop is public raw.githubusercontent.com, so fallback is always
                    // available regardless of GitHub sign-in state.
                    if (!shouldFallbackToGithubOrRethrow(e, isSignedIn = true)) {
                        cacheManager.getStale<CachedReadme>(cacheKey)?.let { stale ->
                            logger.debug("Backend 4xx for readme $owner/$repo, serving stale cache")
                            return Triple(stale.content, stale.languageCode, stale.path)
                        }

                        return null
                    }
                    logger.debug(
                        "Backend infra error for readme $owner/$repo (${e.message}), falling back to raw URL",
                    )
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            cacheManager.getStale<CachedReadme>(cacheKey)?.let { stale ->
                logger.debug("Backend readme failure for $owner/$repo, serving stale cache")
                return Triple(stale.content, stale.languageCode, stale.path)
            }
            throw e
        }

        val result = fetchReadmeFromApi(owner, repo, defaultBranch)

        if (result != null) {
            val cachedReadme =
                CachedReadme(
                    content = result.first,
                    languageCode = result.second,
                    path = result.third,
                )
            cacheManager.put(cacheKey, cachedReadme, README)
        }

        return result
    }

    private fun processReadmeFromBackend(
        dto: GithubReadmeResponseDto,
        owner: String,
        repo: String,
        defaultBranch: String,
    ): Triple<String, String?, String>? {
        val rawContent = dto.content ?: return null
        val decoded =
            try {
                Base64.Mime.decode(rawContent).decodeToString()
            } catch (e: IllegalArgumentException) {
                logger.warn("Failed to base64-decode backend readme for $owner/$repo: ${e.message}")
                return null
            }
        val path = dto.path?.takeIf { it.isNotBlank() } ?: "README.md"
        val baseUrl = "https://raw.githubusercontent.com/$owner/$repo/$defaultBranch/"
        val linkBaseUrl = "https://github.com/$owner/$repo/blob/$defaultBranch/"
        val processed = preprocessMarkdown(markdown = decoded, baseUrl = baseUrl, linkBaseUrl = linkBaseUrl)
        val detectedLang = readmeHelper.detectReadmeLanguage(processed)
        logger.debug("Fetched README via backend (detected language: ${detectedLang ?: "unknown"})")
        return Triple(processed, detectedLang, path)
    }

    private suspend fun fetchReadmeFromApi(
        owner: String,
        repo: String,
        defaultBranch: String,
    ): Triple<String, String?, String>? {
        val baseUrl = "https://raw.githubusercontent.com/$owner/$repo/$defaultBranch/"
        val path = "README.md"

        return try {
            val rawMarkdown =
                gw.raw(
                    url = "$baseUrl$path",
                    operationId = "details-readme-raw:$owner/$repo",
                    request = { targetUrl, ttfbTimeoutMs ->
                        httpClient.prepareGet(targetUrl) {
                            attributes.put(NO_MIRROR_REWRITE, true)
                            timeout {
                                connectTimeoutMillis = ttfbTimeoutMs
                                socketTimeoutMillis = ttfbTimeoutMs
                                requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                            }
                        }
                    },
                    decode = { response ->
                        if (response.status.isSuccess()) response.bodyAsText() else null
                    },
                )

            if (rawMarkdown != null) {
                val linkBaseUrl = "https://github.com/$owner/$repo/blob/$defaultBranch/"
                val processed = preprocessMarkdown(markdown = rawMarkdown, baseUrl = baseUrl, linkBaseUrl = linkBaseUrl)
                val detectedLang = readmeHelper.detectReadmeLanguage(processed)
                logger.debug("Fetched README.md (detected language: ${detectedLang ?: "unknown"})")
                Triple(processed, detectedLang, path)
            } else {
                logger.error("Failed to fetch README.md for $owner/$repo")
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.error("Failed to fetch README.md: ${e.message}")
            null
        }
    }

    override suspend fun getRepoStats(
        owner: String,
        repo: String,
        sourceHost: String?,
    ): RepoStats {
        if (sourceHost != null) return getForgejoRepoStats(owner, repo, sourceHost)

        val cacheKey = "details:stats:v3:$owner/$repo"

        cacheManager.get<RepoStats>(cacheKey)?.let { cached ->
            logger.debug("Cache hit for repo stats $owner/$repo")
            return cached
        }

        val signedIn = isSignedIn()
        val backendResult =
            gw.backend("details-stats:$owner/$repo", demand = TaskDemand.NormalProgress, hasNextHop = signedIn) {
                requireBackendClient().getRepo(owner, repo)
            }
        backendResult.fold(
            onSuccess = { backendRepo ->
                logger.debug("Backend hit for repo stats $owner/$repo")
                val result =
                    RepoStats(
                        stars = backendRepo.stargazersCount,
                        forks = backendRepo.forksCount,
                        openIssues = backendRepo.openIssuesCount,
                        license = backendRepo.license?.spdxId ?: backendRepo.license?.name,
                        totalDownloads = backendRepo.downloadCount,
                    )
                cacheManager.put(cacheKey, result, REPO_STATS)
                return result
            },
            onFailure = { e ->
                if (!shouldFallbackToGithubOrRethrow(e, signedIn)) {
                    cacheManager.getStale<RepoStats>(cacheKey)?.let { stale ->
                        logger.debug("Backend 4xx for stats $owner/$repo, serving stale cache")
                        return stale
                    }
                    throw e
                }
                logger.debug("Backend infra error for stats $owner/$repo (${e.message}), falling back to GitHub")
            },
        )

        return try {
            logger.debug("Backend miss for stats $owner/$repo, falling back to GitHub API")
            val info =
                gw
                    .github("details-stats-gh:$owner/$repo", demand = TaskDemand.NormalProgress, isSignedIn = signedIn) {
                        httpClient.executeRequest<RepoInfoNetwork> {
                            get("/repos/$owner/$repo") {
                                header(HttpHeaders.Accept, "application/vnd.github+json")
                            }
                        }
                    }.getOrThrow()

            val result =
                RepoStats(
                    stars = info.stars,
                    forks = info.forks,
                    openIssues = info.openIssues,
                    license = info.license?.spdxId ?: info.license?.name,
                    totalDownloads = 0,
                )

            cacheManager.put(cacheKey, result, REPO_STATS)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            cacheManager.getStale<RepoStats>(cacheKey)?.let { stale ->
                logger.debug("Network error, using stale cache for stats $owner/$repo")
                return stale
            }
            throw e
        }
    }

    override suspend fun getUserProfile(username: String): GithubUserProfile {
        val cacheKey = "details:profile:$username"

        cacheManager.get<GithubUserProfile>(cacheKey)?.let { cached ->
            logger.debug("Cache hit for user profile $username")
            return cached
        }

        val signedIn = isSignedIn()
        val backendResult =
            gw.backend("details-profile:$username", demand = TaskDemand.NormalProgress, hasNextHop = signedIn) {
                requireBackendClient().getUser(username)
            }
        backendResult.fold(
            onSuccess = { user ->
                val result = user.toDetailsDomainProfile()
                cacheManager.put(cacheKey, result, USER_PROFILE)
                return result
            },
            onFailure = { e ->
                if (!shouldFallbackToGithubOrRethrow(e, signedIn)) {
                    cacheManager.getStale<GithubUserProfile>(cacheKey)?.let { stale ->
                        logger.debug("Backend 4xx for profile $username, serving stale cache")
                        return stale
                    }
                    throw e
                }
                logger.debug("Backend infra error for profile $username (${e.message}), falling back to GitHub")
            },
        )

        return try {
            val user =
                gw
                    .github("details-profile-gh:$username", demand = TaskDemand.NormalProgress, isSignedIn = signedIn) {
                        httpClient.executeRequest<UserProfileNetwork> {
                            get("/users/$username") {
                                header(HttpHeaders.Accept, "application/vnd.github+json")
                            }
                        }
                    }.getOrThrow()

            val result = user.toDetailsDomainProfile()
            cacheManager.put(cacheKey, result, USER_PROFILE)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            cacheManager.getStale<GithubUserProfile>(cacheKey)?.let { stale ->
                logger.debug("Network error, using stale cache for profile $username")
                return stale
            }
            throw e
        }
    }

    private suspend fun getForgejoRepository(
        owner: String,
        name: String,
        sourceHost: String,
    ): GithubRepoSummary {
        val cacheKey = "details:repo:forgejo:$sourceHost:$owner/$name"
        cacheManager.get<GithubRepoSummary>(cacheKey)?.let { return it }
        val client = requireForgejoRegistry().clientFor(sourceHost)
        return try {
            val result =
                gw
                    .forgejo(sourceHost, "details-fj-repo:$owner/$name") { client.getRepository(owner, name) }
                    .getOrThrow()
                    .toDetailsForgejoSummary(sourceHost)
            cacheManager.put(cacheKey, result, REPO_DETAILS)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            cacheManager.getStale<GithubRepoSummary>(cacheKey)?.let { return it }
            throw e
        }
    }

    @Suppress("ReturnCount")
    private suspend fun getForgejoAllReleases(
        owner: String,
        repo: String,
        sourceHost: String,
        bypassCache: Boolean = false,
        allowStale: Boolean = true,
    ): List<GithubRelease> {
        val cacheKey = "details:releases:forgejo:v2:$sourceHost:$owner/$repo"
        if (!bypassCache) {
            cacheManager.get<List<GithubRelease>>(cacheKey)?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val flight = CompletableDeferred<List<GithubRelease>>()
        var inFlight: CompletableDeferred<List<GithubRelease>>? = null
        val leader =
            forgejoReleasesMutex.withLock {
                val existing = forgejoReleasesInFlight[cacheKey]
                if (!bypassCache && existing != null) {
                    inFlight = existing
                    false
                } else {
                    forgejoReleasesInFlight[cacheKey] = flight
                    true
                }
            }
        if (!leader) return inFlight!!.await()
        try {
            val result = loadForgejoAllReleases(owner, repo, sourceHost, cacheKey, allowStale)
            flight.complete(result)
            return result
        } catch (e: CancellationException) {
            flight.cancel(e)
            throw e
        } catch (e: Throwable) {
            flight.completeExceptionally(e)
            throw e
        } finally {
            forgejoReleasesMutex.withLock {
                if (forgejoReleasesInFlight[cacheKey] === flight) {
                    forgejoReleasesInFlight.remove(cacheKey)
                }
            }
        }
    }

    private suspend fun loadForgejoAllReleases(
        owner: String,
        repo: String,
        sourceHost: String,
        cacheKey: String,
        allowStale: Boolean,
    ): List<GithubRelease> {
        val client = requireForgejoRegistry().clientFor(sourceHost)
        return try {
            val releases =
                gw
                    .forgejo(sourceHost, "details-fj-releases:$owner/$repo") { client.getReleases(owner, repo) }
                    .getOrNull()
                    .orEmpty()
            val result =
                releases
                    .filter { it.draft != true }
                    .map { network ->
                        val processedBody =
                            network.body?.let {
                                processForgejoBody(it, sourceHost, owner, repo)
                            }
                        network.copy(body = processedBody).toDomain()
                    }.sortedByDescending { it.publishedAt }
            if (result.isNotEmpty()) cacheManager.put(cacheKey, result, RELEASES)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (allowStale) {
                cacheManager.getStale<List<GithubRelease>>(cacheKey)?.let { return it }
            }
            throw e
        }
    }

    private fun processForgejoBody(
        body: String,
        sourceHost: String,
        owner: String,
        repo: String,
    ): String {
        val normalized = body.replace("\r\n", "\n")
        val baseUrl = "https://$sourceHost/$owner/$repo/raw/branch/HEAD/"
        val linkBaseUrl = "https://$sourceHost/$owner/$repo/src/branch/HEAD/"
        return preprocessMarkdown(markdown = normalized, baseUrl = baseUrl, linkBaseUrl = linkBaseUrl)
    }

    private suspend fun getForgejoReadme(
        owner: String,
        repo: String,
        defaultBranch: String,
        sourceHost: String,
    ): Triple<String, String?, String>? {
        val cacheKey = "details:readme:forgejo:v2:$sourceHost:$owner/$repo"
        cacheManager.get<CachedReadme>(cacheKey)?.let {
            return Triple(it.content, it.languageCode, it.path)
        }
        val client = requireForgejoRegistry().clientFor(sourceHost)

        val dto =
            gw
                .forgejo(sourceHost, "details-fj-readme:$owner/$repo", demand = TaskDemand.NormalProgress) {
                    client.getContentsFile(owner, repo, "README.md", defaultBranch)
                }.getOrNull()
                ?: gw
                    .forgejo(sourceHost, "details-fj-root:$owner/$repo", demand = TaskDemand.NormalProgress) {
                        client.listContentsRoot(owner, repo, defaultBranch)
                    }.getOrNull()
                    ?.firstOrNull { entry ->
                        entry.type == "file" && entry.name?.let { READMEFileNameRegex.matches(it) } == true
                    }?.let { entry ->
                        gw
                            .forgejo(sourceHost, "details-fj-readme-alt:$owner/$repo", demand = TaskDemand.NormalProgress) {
                                client.getContentsFile(owner, repo, entry.path ?: entry.name!!, defaultBranch)
                            }.getOrNull()
                    }
                ?: run {
                    cacheManager.getStale<CachedReadme>(cacheKey)?.let {
                        return Triple(it.content, it.languageCode, it.path)
                    }
                    return null
                }

        val rawContent = dto.content ?: return null
        val decoded =
            try {
                Base64.Mime.decode(rawContent).decodeToString()
            } catch (e: IllegalArgumentException) {
                logger.warn("Failed to decode Forgejo readme for $sourceHost/$owner/$repo: ${e.message}")
                return null
            }
        val path = dto.path?.takeIf { it.isNotBlank() } ?: "README.md"

        val baseUrl = "https://$sourceHost/$owner/$repo/raw/branch/$defaultBranch/"
        val linkBaseUrl = "https://$sourceHost/$owner/$repo/src/branch/$defaultBranch/"
        val processed = preprocessMarkdown(markdown = decoded, baseUrl = baseUrl, linkBaseUrl = linkBaseUrl)
        val detected = readmeHelper.detectReadmeLanguage(processed)
        cacheManager.put(
            cacheKey,
            CachedReadme(content = processed, languageCode = detected, path = path),
            README,
        )
        return Triple(processed, detected, path)
    }

    private companion object {
        private val READMEFileNameRegex = Regex("""^README(\..+)?$""", RegexOption.IGNORE_CASE)
        private const val LATEST_LIST_PAGE_SIZE = 10
        private const val HTTP_SERVER_ERROR_MIN = 500
        private const val HTTP_SERVER_ERROR_MAX = 599
    }

    private suspend fun getForgejoRepoStats(
        owner: String,
        repo: String,
        sourceHost: String,
    ): RepoStats {
        val cacheKey = "details:stats:forgejo:v2:$sourceHost:$owner/$repo"
        cacheManager.get<RepoStats>(cacheKey)?.let { return it }
        val client = requireForgejoRegistry().clientFor(sourceHost)
        return try {
            val info =
                gw
                    .forgejo(sourceHost, "details-fj-stats:$owner/$repo", demand = TaskDemand.NormalProgress) {
                        client.getRepository(owner, repo)
                    }.getOrThrow()

            val license = detectForgejoLicense(sourceHost, client, owner, repo, info.defaultBranch ?: "main")
            val downloads = sumForgejoReleaseDownloads(sourceHost, owner, repo)
            val result =
                RepoStats(
                    stars = info.starsCount,
                    forks = info.forksCount,
                    openIssues = info.openIssuesCount,
                    license = license,
                    totalDownloads = downloads,
                )
            cacheManager.put(cacheKey, result, REPO_STATS)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            cacheManager.getStale<RepoStats>(cacheKey)?.let { return it }
            throw e
        }
    }

    private suspend fun detectForgejoLicense(
        sourceHost: String,
        client: zed.rainxch.core.data.network.ForgejoApiClient,
        owner: String,
        repo: String,
        ref: String,
    ): String? {
        val candidates = listOf("LICENSE", "LICENSE.md", "LICENSE.txt", "COPYING")
        val raw =
            candidates
                .firstNotNullOfOrNull { name ->
                    gw
                        .forgejo(
                            host = sourceHost,
                            operationId = "details-fj-license:$owner/$repo:$name",
                            trafficClass = NetworkTrafficClass.BatchScan,
                            demand = TaskDemand.SpareCapacityOnly,
                        ) {
                            client.getContentsFile(owner, repo, name, ref)
                        }.getOrNull()
                }?.content
        val text =
            raw?.let { encoded ->
                try {
                    Base64.Mime
                        .decode(encoded)
                        .decodeToString()
                        .take(400)
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
        return text?.let { spdxFromLicenseHeader(it) }
    }

    private suspend fun sumForgejoReleaseDownloads(
        sourceHost: String,
        owner: String,
        repo: String,
    ): Long {
        val cacheKey = "details:releases:forgejo:v2:$sourceHost:$owner/$repo"
        val cached = cacheManager.get<List<GithubRelease>>(cacheKey).orEmpty()
        val releases =
            if (cached.isNotEmpty()) {
                cached
            } else {
                try {
                    getForgejoAllReleases(owner, repo, sourceHost)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.debug("Forgejo downloads sum: releases fetch failed: ${e.message}")
                    return 0L
                }
            }
        return releases.sumOf { release ->
            release.assets.sumOf { it.downloadCount }
        }
    }

    override suspend fun checkAttestations(
        owner: String,
        repo: String,
        sha256Digest: String,
    ): Boolean =
        try {
            val response =
                gw
                    .github(
                        operationId = "details-attestations:$owner/$repo",
                        trafficClass = NetworkTrafficClass.BatchScan,
                        demand = TaskDemand.SpareCapacityOnly,
                        isSignedIn = isSignedIn(),
                    ) {
                        httpClient.executeRequest<AttestationsResponse> {
                            get("/repos/$owner/$repo/attestations/sha256:$sha256Digest") {
                                header(HttpHeaders.Accept, "application/vnd.github+json")
                            }
                        }
                    }.getOrNull()
            response != null && response.attestations.isNotEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug("Attestation check failed for $owner/$repo: ${e.message}")
            false
        }

    override suspend fun fetchRawMarkdown(url: String): String? {
        val fetchUrl =
            if (url.startsWith("https://github.com/") && url.contains("/blob/")) {
                url
                    .replaceFirst("https://github.com/", "https://raw.githubusercontent.com/")
                    .replaceFirst("/blob/", "/")
            } else {
                url
            }

        return try {
            val rawMarkdown =
                gw.raw(
                    url = fetchUrl,
                    operationId = "details-raw-md:$fetchUrl",
                    request = { targetUrl, ttfbTimeoutMs ->
                        httpClient.prepareGet(targetUrl) {
                            attributes.put(NO_MIRROR_REWRITE, true)
                            timeout {
                                connectTimeoutMillis = ttfbTimeoutMs
                                socketTimeoutMillis = ttfbTimeoutMs
                                requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                            }
                        }
                    },
                    decode = { response ->
                        if (response.status.isSuccess()) response.bodyAsText() else null
                    },
                )

            if (rawMarkdown != null) {
                val match =
                    Regex(
                        """https://(?:raw\.githubusercontent\.com|github\.com)/([^/]+)/([^/]+)/(?:(?:blob|raw)/)?([^/]+)/(.*)""",
                    ).find(url)
                if (match != null) {
                    val owner = match.groupValues[1]
                    val repo = match.groupValues[2]
                    val branch = match.groupValues[3]
                    val path = match.groupValues[4]

                    val basePath = path.substringBeforeLast("/", "")
                    val pathPrefix = if (basePath.isNotEmpty()) "$basePath/" else ""

                    val baseUrl = "https://raw.githubusercontent.com/$owner/$repo/$branch/$pathPrefix"
                    val linkBaseUrl = "https://github.com/$owner/$repo/blob/$branch/$pathPrefix"

                    preprocessMarkdown(markdown = rawMarkdown, baseUrl = baseUrl, linkBaseUrl = linkBaseUrl)
                } else {
                    rawMarkdown
                }
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to fetch raw markdown from $url: ${e.message}")
            null
        }
    }
}
