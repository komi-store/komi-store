package zed.rainxch.search.data.repository

import androidx.collection.LruCache
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.cache.CacheManager.CacheTtl.SEARCH_RESULTS
import zed.rainxch.core.data.dto.GithubRepoNetworkModel
import zed.rainxch.core.data.dto.GithubRepoSearchResponse
import zed.rainxch.core.data.mappers.toSummary
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.BackgroundRequest
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.data.network.executeRequest
import zed.rainxch.core.data.network.shouldFallbackToGithubOrRethrow
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.getPlatform
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.repository.PaginatedDiscoveryRepositories
import zed.rainxch.core.domain.model.repository.RepositoryReference
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.repository.RateLimitRepository
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.domain.model.ExploreResult
import zed.rainxch.domain.model.ProgrammingLanguage
import zed.rainxch.domain.model.SearchSource
import zed.rainxch.domain.model.SortBy
import zed.rainxch.domain.model.SortOrder
import zed.rainxch.domain.repository.SearchRepository
import zed.rainxch.search.data.dto.AssetNetworkModel
import zed.rainxch.search.data.dto.GithubReleaseNetworkModel
import zed.rainxch.search.data.utils.buildGithubSearchQuery
import zed.rainxch.search.data.utils.firstInstallablePage
import zed.rainxch.search.data.utils.getOrNullIfNotFound
import zed.rainxch.search.data.utils.installerCandidates
import zed.rainxch.search.data.utils.mayHoldWindowsApp
import zed.rainxch.search.data.utils.needsGithubHits
import zed.rainxch.search.data.utils.withGithubHits

@Suppress("LargeClass", "LongParameterList")
class SearchRepositoryImpl(
    private val clientProvider: GitHubClientProvider,
    private val backendApiClient: BackendApiClient,
    private val cacheManager: CacheManager,
    private val forgejoClientRegistry: zed.rainxch.core.data.network.ForgejoClientRegistry,
    private val tokenStore: zed.rainxch.core.data.data_source.TokenStore,
    gateway: NetworkGateway? = null,
    private val rateLimitRepository: RateLimitRepository? = null,
) : SearchRepository {
    private val httpClient: HttpClient get() = clientProvider.client
    private val networkRunner = GatewayNetworkRunner(gateway)
    private val releaseCheckCache = LruCache<String, CachedReleaseCheck>(maxSize = 500)
    private val loadedFallbackPage = LruCache<String, GithubRepoSearchResponse>(maxSize = 1)
    private val cacheMutex = Mutex()
    private var lastCredentialKey: String? = null
    private val searchCacheKeysByCredential = mutableMapOf<String, MutableSet<String>>()

    companion object {
        private const val OWNER = "SearchRepository"
        private const val PER_PAGE = 100
        private const val PER_CHECK_TIMEOUT_MS = 4000L
        private const val BACKEND_CHECK_TIMEOUT_MS = 3000L
        private const val RELEASES_PER_CHECK = 5
        private const val BACKEND_PAGE_SIZE = 20
        private const val MAX_FALLBACK_CANDIDATES = 20
        private const val FALLBACK_STEPS_PER_PAGE = PER_PAGE / MAX_FALLBACK_CANDIDATES

        // GitHub answers no search beyond its first 1,000 results, whatever the total says.
        private const val MAX_GITHUB_RESULTS = 1000
        private const val MAX_GITHUB_CHECKS = 10
        private const val GITHUB_HITS_PAGE_SIZE = BACKEND_PAGE_SIZE + MAX_GITHUB_CHECKS
        private const val GITHUB_HITS_TIMEOUT_MS = 4000L
        private const val GITHUB_SEARCH_RESOURCE = "search"
    }

    @Suppress("TooGenericExceptionCaught", "LongMethod", "CyclomaticComplexMethod")
    override fun searchRepositories(
        query: String,
        platform: DiscoveryPlatform,
        language: ProgrammingLanguage,
        sortBy: SortBy,
        sortOrder: SortOrder,
        page: Int,
        source: SearchSource,
    ): Flow<PaginatedDiscoveryRepositories> =
        channelFlow {
            val link = forgeSearchLink(query, source)
            val forgeHost = link?.source?.host ?: (source as? SearchSource.Forgejo)?.host
            if (forgeHost != null) {
                forgejoSearch(forgeHost, query, page, link, userInitiated = page == 1)
                return@channelFlow
            }

            val credentialGeneration = currentCredentialKey()
            val cacheKey =
                searchCacheKey(
                    query = query,
                    platform = platform,
                    language = language,
                    sortBy = sortBy,
                    sortOrder = sortOrder,
                    page = page,
                    credentialGeneration = credentialGeneration,
                )
            cacheMutex.withLock {
                searchCacheKeysByCredential
                    .getOrPut(credentialGeneration) { mutableSetOf() }
                    .add(cacheKey)
            }

            val cached = cacheManager.get<PaginatedDiscoveryRepositories>(cacheKey)
            if (cached != null) {
                send(cached)
                return@channelFlow
            }

            val privateMatches =
                if (page == 1 && query.isNotBlank()) {
                    searchPrivateRepos(query, platform, language, credentialGeneration)
                } else {
                    CheckedRepos(emptyList())
                }

            val backendResult = tryBackendSearch(query, platform, sortBy, page)
            if (backendResult == null) {
                try {
                    fallbackGithubSearch(
                        query = query,
                        platform = platform,
                        language = language,
                        sortBy = sortBy,
                        sortOrder = sortOrder,
                        page = page,
                        cacheKey = cacheKey,
                        privateMatches = privateMatches,
                        credentialGeneration = credentialGeneration,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Throwing would cancel the collector before it takes the private matches already sent.
                    close(e)
                }
                return@channelFlow
            }

            if (page > 1 || !backendResult.needsGithubHits(query, BACKEND_PAGE_SIZE)) {
                val combined = backendResult.prepend(privateMatches.repos)
                if (privateMatches.isComplete) cacheManager.put(cacheKey, combined, SEARCH_RESULTS)
                send(combined)
                return@channelFlow
            }

            send(backendResult.prepend(privateMatches.repos))

            val searchQuery = buildGithubSearchQuery(query, language.queryValue)
            val signedIn = isSignedIn()
            val candidates = findGithubCandidates(searchQuery, backendResult.repos, sortBy, sortOrder, signedIn)
            val hits =
                verifyBatch(
                    items = candidates.orEmpty(),
                    searchPlatform = platform,
                    signedIn = signedIn,
                    credentialGeneration = credentialGeneration,
                    viaBackend = true,
                )
            // Only the new hits: resending the index page would undo favourite and star changes made meanwhile.
            if (hits.repos.isNotEmpty()) send(backendResult.copy(repos = hits.repos))
            if (candidates != null && hits.isComplete && privateMatches.isComplete) {
                val combined = backendResult.withGithubHits(hits.repos).prepend(privateMatches.repos)
                cacheManager.put(cacheKey, combined, SEARCH_RESULTS)
            }
        }.flowOn(Dispatchers.IO)

    private suspend fun isSignedIn(): Boolean =
        try {
            tokenStore.currentToken()?.accessToken?.isNotBlank() == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    private suspend fun currentCredentialKey(): String {
        val token =
            try {
                tokenStore.currentToken()?.accessToken?.trim()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        val key =
            if (token.isNullOrEmpty()) {
                "anon"
            } else {
                "auth:${token.hashCode().toUInt().toString(16)}"
            }
        val keysToInvalidate = mutableListOf<String>()
        cacheMutex.withLock {
            val previous = lastCredentialKey
            if (previous != null && previous != key) {
                releaseCheckCache.evictAll()
                loadedFallbackPage.evictAll()
                keysToInvalidate += searchCacheKeysByCredential.values.flatten()
                searchCacheKeysByCredential.clear()
            }
            lastCredentialKey = key
        }
        keysToInvalidate.forEach { staleKey -> cacheManager.invalidate(staleKey) }
        return key
    }

    @Suppress("ReturnCount")
    private suspend fun searchPrivateRepos(
        query: String,
        platform: DiscoveryPlatform,
        language: ProgrammingLanguage,
        credentialGeneration: String,
    ): CheckedRepos {
        if (!isSignedIn()) return CheckedRepos(emptyList())

        val safeQuery = query.trim().replace("\"", "")
        val q =
            buildString {
                append("\"$safeQuery\" in:name,description fork:true is:private")
                if (language != ProgrammingLanguage.All && language.queryValue != null) {
                    append(" language:${language.queryValue}")
                }
            }

        return try {
            val response =
                networkRunner
                    .runGithubResult(
                        owner = OWNER,
                        operationId = "search-private:$safeQuery",
                        source = NetworkSource.Search,
                        trafficClass = NetworkTrafficClass.InteractiveUi,
                        demand = TaskDemand.ForegroundNeeded,
                        userInitiated = true,
                        isSignedInOverride = true,
                    ) {
                        httpClient.executeRequest<GithubRepoSearchResponse> {
                            get("/search/repositories") {
                                parameter("q", q)
                                parameter("per_page", 20)
                            }
                        }
                    }.getOrNull() ?: return CheckedRepos(emptyList(), isComplete = false)

            val privateItems = response.items.filter { it.private }
            if (platform == DiscoveryPlatform.All) {
                CheckedRepos(privateItems.map { it.toSummary() })
            } else {
                verifyBatch(privateItems, platform, signedIn = true, credentialGeneration = credentialGeneration)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            CheckedRepos(emptyList(), isComplete = false)
        }
    }

    private fun PaginatedDiscoveryRepositories.prepend(extra: List<GithubRepoSummary>): PaginatedDiscoveryRepositories {
        if (extra.isEmpty()) return this
        val existingIds = repos.mapTo(mutableSetOf()) { it.id }
        val deduped = extra.filter { it.id !in existingIds }
        if (deduped.isEmpty()) return this
        return copy(
            repos = deduped + repos,
            totalCount = totalCount?.plus(deduped.size),
        )
    }

    @Suppress("LongMethod")
    private suspend fun kotlinx.coroutines.channels.ProducerScope<PaginatedDiscoveryRepositories>.forgejoSearch(
        host: String,
        query: String,
        page: Int,
        link: RepositoryReference?,
        userInitiated: Boolean,
    ) {
        val client = forgejoClientRegistry.clientFor(host)
        val repos =
            if (link != null) {
                listOfNotNull(
                    networkRunner
                        .runForgejoResult(
                            host = host,
                            owner = OWNER,
                            operationId = "search-forgejo-link:$host:${link.owner}/${link.repo}",
                            source = NetworkSource.Search,
                            trafficClass = NetworkTrafficClass.InteractiveUi,
                            demand = TaskDemand.ForegroundNeeded,
                            userInitiated = userInitiated,
                        ) {
                            client.getRepository(link.owner, link.repo)
                        }.getOrNullIfNotFound(),
                )
            } else {
                networkRunner
                    .runForgejoResult(
                        host = host,
                        owner = OWNER,
                        operationId = "search-forgejo:$host:$page",
                        source = NetworkSource.Search,
                        trafficClass = NetworkTrafficClass.InteractiveUi,
                        demand = TaskDemand.ForegroundNeeded,
                        userInitiated = userInitiated,
                    ) {
                        client.searchRepositories(query = query, page = page, limit = PER_PAGE)
                    }.getOrThrow()
                    .data
            }
        val summaries =
            repos.map { repo ->
                GithubRepoSummary(
                    id =
                        zed.rainxch.core.domain.utils.RepoIdCodec
                            .encode(host, repo.id),
                    name = repo.name,
                    fullName = repo.fullName ?: "${repo.owner.login}/${repo.name}",
                    owner =
                        GithubUser(
                            id = repo.owner.id,
                            login = repo.owner.login,
                            avatarUrl = repo.owner.avatarUrl,
                            htmlUrl = repo.owner.htmlUrl,
                        ),
                    description = repo.description,
                    defaultBranch = repo.defaultBranch ?: "main",
                    htmlUrl = repo.htmlUrl,
                    stargazersCount = repo.starsCount,
                    forksCount = repo.forksCount,
                    language = repo.language,
                    topics = null,
                    releasesUrl = "${repo.htmlUrl}/releases",
                    updatedAt = repo.updatedAt ?: "",
                    isFork = false,
                    sourceHost = host,
                )
            }
        send(
            PaginatedDiscoveryRepositories(
                repos = summaries,
                hasMore = link == null && repos.size >= PER_PAGE,
                nextPageIndex = page + 1,
                totalCount = null,
                passthroughAttempted = link != null,
            ),
        )
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "ReturnCount")
    private suspend fun tryBackendSearch(
        query: String,
        platform: DiscoveryPlatform,
        sortBy: SortBy,
        page: Int,
    ): PaginatedDiscoveryRepositories? {
        if (query.isBlank()) return null

        if (sortBy == SortBy.MostForks) return null

        val platformSlug =
            when (platform) {
                DiscoveryPlatform.Android -> "android"
                DiscoveryPlatform.Windows -> "windows"
                DiscoveryPlatform.Macos -> "macos"
                DiscoveryPlatform.Linux -> "linux"
                DiscoveryPlatform.Ios -> return null
                DiscoveryPlatform.All -> null
            }

        val sort =
            when (sortBy) {
                SortBy.MostStars -> "stars"
                SortBy.BestMatch -> "relevance"
                SortBy.RecentlyUpdated -> "updated"
                SortBy.RecentlyReleased -> "releases"
                SortBy.MostForks -> null
            }

        val signedIn = isSignedIn()
        val offset = (page - 1) * BACKEND_PAGE_SIZE
        val result =
            networkRunner.runBackendResult(
                owner = OWNER,
                operationId = "search-backend:$page",
                source = NetworkSource.Search,
                trafficClass = NetworkTrafficClass.InteractiveUi,
                demand = TaskDemand.ForegroundNeeded,
                userInitiated = page == 1,
                hasNextHop = signedIn,
            ) {
                backendApiClient.search(
                    query = query,
                    platform = platformSlug,
                    sort = sort,
                    limit = BACKEND_PAGE_SIZE,
                    offset = offset,
                )
            }

        return result.fold(
            onSuccess = { searchResponse ->
                val repos = searchResponse.items.map { it.toSummary(platform) }
                val hasMore = offset + repos.size < searchResponse.totalHits
                PaginatedDiscoveryRepositories(
                    repos = repos,
                    hasMore = hasMore,
                    nextPageIndex = page + 1,
                    totalCount = searchResponse.totalHits,
                    passthroughAttempted = searchResponse.passthroughAttempted,
                )
            },
            onFailure = { e ->

                if (!shouldFallbackToGithubOrRethrow(e, signedIn)) {
                    throw e
                }
                null
            },
        )
    }

    @Suppress("LongMethod", "LongParameterList", "ReturnCount")
    private suspend fun kotlinx.coroutines.channels.ProducerScope<PaginatedDiscoveryRepositories>.fallbackGithubSearch(
        query: String,
        platform: DiscoveryPlatform,
        language: ProgrammingLanguage,
        sortBy: SortBy,
        sortOrder: SortOrder,
        page: Int,
        cacheKey: String,
        privateMatches: CheckedRepos,
        credentialGeneration: String,
    ) {
        // Sent before the public search, so they stay on screen when it fails.
        if (privateMatches.repos.isNotEmpty()) {
            send(PaginatedDiscoveryRepositories(repos = privateMatches.repos, hasMore = false, nextPageIndex = page))
        }

        val searchQuery = buildGithubSearchQuery(query, language.queryValue)
        val signedIn = isSignedIn()
        var isComplete = privateMatches.isComplete
        val result =
            firstInstallablePage(page) { currentPage ->
                currentCoroutineContext().ensureActive()
                val githubPage = (currentPage - 1) / FALLBACK_STEPS_PER_PAGE + 1
                val step = (currentPage - 1) % FALLBACK_STEPS_PER_PAGE
                val pageKey = "$credentialGeneration:$searchQuery:${sortBy.name}:${sortOrder.name}:$githubPage"
                // Only the first step asks GitHub, the next ones go on through the results it loaded.
                val loaded = if (step == 0) null else loadedFallbackPage[pageKey]
                val response =
                    loaded
                        ?: githubSearchPage(
                            searchQuery = searchQuery,
                            sortBy = sortBy,
                            sortOrder = sortOrder,
                            page = githubPage,
                            perPage = PER_PAGE,
                            signedIn = signedIn,
                            userInitiated = page == 1 && currentPage == page,
                        )
                loadedFallbackPage.put(pageKey, response)
                val checked =
                    verifyBatch(
                        items = response.items.drop(step * MAX_FALLBACK_CANDIDATES).take(MAX_FALLBACK_CANDIDATES),
                        searchPlatform = platform,
                        signedIn = signedIn,
                        credentialGeneration = credentialGeneration,
                    )
                // Without a single answer an empty page would read as "nothing found".
                checked.refusal?.let { throw it }
                isComplete = isComplete && checked.isComplete
                PaginatedDiscoveryRepositories(
                    repos = checked.repos,
                    hasMore =
                        response.items.isNotEmpty() &&
                            currentPage * MAX_FALLBACK_CANDIDATES < minOf(response.totalCount, MAX_GITHUB_RESULTS),
                    nextPageIndex = currentPage + 1,
                    totalCount = response.totalCount,
                )
            }
        val combined = result.prepend(privateMatches.repos)
        if (isComplete && result.repos.isNotEmpty()) cacheManager.put(cacheKey, combined, SEARCH_RESULTS)
        send(combined)
    }

    // Null means GitHub gave no answer, so the caller must not cache the page as complete.
    private suspend fun findGithubCandidates(
        searchQuery: String,
        known: List<GithubRepoSummary>,
        sortBy: SortBy,
        sortOrder: SortOrder,
        signedIn: Boolean,
    ): List<GithubRepoNetworkModel>? {
        if (isGithubSearchLimited()) return null

        return try {
            withTimeoutOrNull(GITHUB_HITS_TIMEOUT_MS) {
                withContext(BackgroundRequest()) {
                    githubSearchPage(
                        searchQuery = searchQuery,
                        sortBy = sortBy,
                        sortOrder = sortOrder,
                        page = 1,
                        perPage = GITHUB_HITS_PAGE_SIZE,
                        signedIn = signedIn,
                        userInitiated = false,
                    )
                }.items.installerCandidates(known, MAX_GITHUB_CHECKS)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun isGithubSearchLimited(): Boolean {
        val info = rateLimitRepository?.getCurrentRateLimit()
        return info?.resource == GITHUB_SEARCH_RESOURCE && info.isCurrentlyLimited()
    }

    @Suppress("LongParameterList")
    private suspend fun githubSearchPage(
        searchQuery: String,
        sortBy: SortBy,
        sortOrder: SortOrder,
        page: Int,
        perPage: Int,
        signedIn: Boolean,
        userInitiated: Boolean,
    ): GithubRepoSearchResponse {
        val sort = sortBy.toGithubSortParam()
        return networkRunner
            .runGithubResult(
                owner = OWNER,
                operationId = "search-github:$page",
                source = NetworkSource.Search,
                trafficClass = NetworkTrafficClass.InteractiveUi,
                demand = TaskDemand.ForegroundNeeded,
                userInitiated = userInitiated,
                isSignedInOverride = signedIn,
            ) {
                httpClient.executeRequest<GithubRepoSearchResponse> {
                    get("/search/repositories") {
                        parameter("q", searchQuery)
                        parameter("per_page", perPage)
                        parameter("page", page)
                        if (sort != null) {
                            parameter("sort", sort)
                            parameter("order", sortOrder.toGithubParam())
                        }
                    }
                }
            }.getOrElse { error ->
                if (error is HttpStatusException && error.isRateLimitedResponse) {
                    throw error.toRateLimitExceptionOrNull()!!
                }
                throw error
            }
    }

    // A refused, failed or slow check skips only its own repo and leaves no entry, so it is asked again next time.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun verifyBatch(
        items: List<GithubRepoNetworkModel>,
        searchPlatform: DiscoveryPlatform,
        signedIn: Boolean,
        credentialGeneration: String,
        viaBackend: Boolean = false,
    ): CheckedRepos {
        val semaphore = Semaphore(networkRunner.batchConcurrencyCap())
        val checkTimeoutMs = if (viaBackend) BACKEND_CHECK_TIMEOUT_MS else PER_CHECK_TIMEOUT_MS

        val checks =
            coroutineScope {
                items
                    .map { repo ->
                        async {
                            try {
                                val check =
                                    semaphore.withPermit {
                                        withTimeoutOrNull(checkTimeoutMs) {
                                            checkRepoHasInstallersCached(
                                                repo = repo,
                                                targetPlatform = searchPlatform,
                                                signedIn = signedIn,
                                                credentialGeneration = credentialGeneration,
                                                viaBackend = viaBackend,
                                            )
                                        }
                                    }
                                Result.success(check)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Result.failure<CachedReleaseCheck?>(e)
                            }
                        }
                    }.awaitAll()
            }

        val answered = checks.mapNotNull { it.getOrNull() }
        return CheckedRepos(
            repos = answered.mapNotNull { it.summary },
            isComplete = answered.size == items.size,
            refusal = if (answered.isEmpty()) checks.firstNotNullOfOrNull { it.exceptionOrNull()?.asRefusal() } else null,
        )
    }

    private fun Throwable.asRefusal(): Exception? =
        when (this) {
            is GatewayAccessDeniedException -> this
            is RateLimitException -> this
            is HttpStatusException -> toRateLimitExceptionOrNull()
            else -> null
        }

    private suspend fun fetchReleases(
        repo: GithubRepoNetworkModel,
        signedIn: Boolean,
        viaBackend: Boolean,
    ): List<GithubReleaseNetworkModel> =
        if (viaBackend) {
            networkRunner
                .runBackendResult(
                    owner = OWNER,
                    operationId = "search-verify-be:${repo.owner.login}/${repo.name}",
                    source = NetworkSource.Search,
                    trafficClass = NetworkTrafficClass.BatchScan,
                    demand = TaskDemand.SpareCapacityOnly,
                    hasNextHop = false,
                ) {
                    backendApiClient.getReleases(repo.owner.login, repo.name, perPage = RELEASES_PER_CHECK)
                }.getOrThrow()
                .map { release ->
                    GithubReleaseNetworkModel(
                        draft = release.draft,
                        prerelease = release.prerelease,
                        assets = release.assets.map { AssetNetworkModel(it.name) },
                        publishedAt = release.publishedAt,
                    )
                }
        } else {
            networkRunner
                .runGithubResult(
                    owner = OWNER,
                    operationId = "search-verify:${repo.owner.login}/${repo.name}",
                    source = NetworkSource.Search,
                    trafficClass = NetworkTrafficClass.BatchScan,
                    demand = TaskDemand.SpareCapacityOnly,
                    isSignedInOverride = signedIn,
                ) {
                    httpClient.executeRequest<List<GithubReleaseNetworkModel>> {
                        get("/repos/${repo.owner.login}/${repo.name}/releases") {
                            header("Accept", "application/vnd.github.v3+json")
                            parameter("per_page", RELEASES_PER_CHECK)
                        }
                    }
                }.getOrThrow()
        }

    private suspend fun checkRepoHasInstallers(
        repo: GithubRepoNetworkModel,
        targetPlatform: DiscoveryPlatform,
        signedIn: Boolean,
        viaBackend: Boolean,
    ): GithubRepoSummary? {
        val stableRelease =
            fetchReleases(repo, signedIn, viaBackend).firstOrNull {
                it.draft != true && it.prerelease != true
            }

        if (stableRelease == null || stableRelease.assets.isEmpty()) {
            return null
        }

        val assetNames = stableRelease.assets.map { it.name }
        val hasRelevantAssets = assetNames.any { assetMatchesPlatform(it, targetPlatform) }
        val hasWindowsPackage =
            !hasRelevantAssets &&
                viaBackend &&
                getPlatform() == Platform.WINDOWS &&
                mayHoldWindowsApp(assetNames, targetPlatform) &&
                hasWindowsPackage(repo)

        return if (hasRelevantAssets || hasWindowsPackage) {
            val platforms = detectAvailablePlatforms(assetNames)
            val summary = repo.toSummary()
            summary.copy(
                updatedAt = stableRelease.publishedAt ?: summary.updatedAt,
                availablePlatforms = if (hasWindowsPackage) platforms + DiscoveryPlatform.Windows else platforms,
            )
        } else {
            null
        }
    }

    private suspend fun hasWindowsPackage(repo: GithubRepoNetworkModel): Boolean {
        val answer =
            networkRunner
                .runBackendResult(
                    owner = OWNER,
                    operationId = "search-windows-zip:${repo.owner.login}/${repo.name}",
                    source = NetworkSource.Search,
                    trafficClass = NetworkTrafficClass.BatchScan,
                    demand = TaskDemand.SpareCapacityOnly,
                    hasNextHop = false,
                ) {
                    backendApiClient.getWindowsPackage(repo.owner.login, repo.name)
                }.getOrThrow()
        // Failing keeps a "not yet" out of releaseCheckCache, so the next search asks again.
        check(answer.checked || answer.windowsPackage != null) { "The server is still opening the files" }
        return answer.windowsPackage != null
    }

    private fun releaseCheckKey(
        repo: GithubRepoNetworkModel,
        targetPlatform: DiscoveryPlatform,
        credentialGeneration: String,
        viaBackend: Boolean,
    ): String = "$credentialGeneration:${repo.owner.login}/${repo.name}:LATEST_PLATFORM_${targetPlatform.name}:$viaBackend"

    private suspend fun checkRepoHasInstallersCached(
        repo: GithubRepoNetworkModel,
        targetPlatform: DiscoveryPlatform,
        signedIn: Boolean,
        credentialGeneration: String,
        viaBackend: Boolean,
    ): CachedReleaseCheck {
        val key = releaseCheckKey(repo, targetPlatform, credentialGeneration, viaBackend)
        val cached = cacheMutex.withLock { releaseCheckCache[key] }
        if (cached != null) {
            return cached
        }

        val result = CachedReleaseCheck(checkRepoHasInstallers(repo, targetPlatform, signedIn, viaBackend))
        cacheMutex.withLock {
            releaseCheckCache.put(key, result)
        }
        return result
    }

    private class CachedReleaseCheck(
        val summary: GithubRepoSummary?,
    )

    // Not complete when a repo got no answer: such a page must not be cached. The refusal is set only when no repo got one.
    private class CheckedRepos(
        val repos: List<GithubRepoSummary>,
        val isComplete: Boolean = true,
        val refusal: Exception? = null,
    )

    override suspend fun exploreFromGithub(
        query: String,
        platform: DiscoveryPlatform,
        page: Int,
    ): ExploreResult {
        val platformSlug = platform.toExplorePlatformSlug()

        val response =
            networkRunner
                .runBackendResult(
                    owner = OWNER,
                    operationId = "search-explore:$page",
                    source = NetworkSource.Search,
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    demand = TaskDemand.ForegroundNeeded,
                    userInitiated = page == 1,
                ) {
                    backendApiClient.searchExplore(
                        query = query,
                        platform = platformSlug,
                        page = page,
                    )
                }.getOrThrow()

        return ExploreResult(
            repos = response.items.map { it.toSummary() },
            page = response.page,
            hasMore = response.hasMore,
        )
    }
}
