package zed.rainxch.home.data.repository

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
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.cache.CacheManager.CacheTtl.HOME_REPOS
import zed.rainxch.core.data.dto.GithubRepoNetworkModel
import zed.rainxch.core.data.dto.GithubRepoSearchResponse
import zed.rainxch.core.data.dto.RepoByIdNetwork
import zed.rainxch.core.data.mappers.toSummary
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.data.network.executeRequest
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.repository.PaginatedDiscoveryRepositories
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.utils.isLinuxInstaller
import zed.rainxch.core.domain.utils.isWindowsInstaller
import zed.rainxch.home.data.data_source.CachedRepositoriesDataSource
import zed.rainxch.home.data.dto.CachedRepoResponse
import zed.rainxch.home.data.mappers.toGithubRepoSummary
import zed.rainxch.home.domain.repository.HomeRepository
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds

@Suppress("LargeClass")
class HomeRepositoryImpl(
    private val clientProvider: GitHubClientProvider,
    private val devicePlatform: Platform,
    private val cachedDataSource: CachedRepositoriesDataSource,
    private val logger: KomiStoreLogger,
    private val cacheManager: CacheManager,
    gateway: NetworkGateway? = null,
) : HomeRepository {
    private val httpClient: HttpClient get() = clientProvider.client
    private val networkRunner = GatewayNetworkRunner(gateway)

    private fun cacheKey(
        category: String,
        requestedPlatforms: Set<DiscoveryPlatform>,
        page: Int,
    ): String {
        val effective = requestedPlatforms.normalize()
        val token =
            if (effective.isEmpty()) {
                "all"
            } else {
                effective.map { it.name }.sorted().joinToString(separator = "+")
            }
        return "home:$category:$token:page$page"
    }

    private suspend fun loadCachedReposForSet(
        platforms: Set<DiscoveryPlatform>,
        fetchSingle: suspend (DiscoveryPlatform) -> CachedRepoResponse?,
    ): CachedRepoResponse? {
        val effective = platforms.normalize()
        return when (effective.size) {
            0 -> {
                fetchSingle(DiscoveryPlatform.All)
            }

            1 -> {
                fetchSingle(effective.first())
            }

            else -> {
                fetchSingle(DiscoveryPlatform.All)?.let { response ->
                    response.copy(
                        repositories =
                            response.repositories.filter { repo ->
                                repo.availablePlatforms.any { it in effective }
                            },
                    )
                }
            }
        }
    }

    private data class CategoryFlowSpec(
        val category: String,
        val platforms: Set<DiscoveryPlatform>,
        val page: Int,
        val forceRefresh: Boolean,
        val fetchMirror: suspend (DiscoveryPlatform) -> CachedRepoResponse?,
        val baseQuery: String,
        val sort: String,
    )

    private data class SearchReposSpec(
        val platforms: Set<DiscoveryPlatform>,
        val baseQuery: String,
        val sort: String,
        val order: String = "desc",
        val startPage: Int,
        val category: String,
        val desiredCount: Int = 10,
        val userInitiated: Boolean = false,
    )

    override fun getTrendingRepositories(
        platforms: Set<DiscoveryPlatform>,
        page: Int,
        forceRefresh: Boolean,
    ): Flow<PaginatedDiscoveryRepositories> {
        val thirtyDaysAgo =
            Clock.System
                .now()
                .minus(30.days)
                .toLocalDateTime(TimeZone.UTC)
                .date
        return loadCategoryFlow(
            CategoryFlowSpec(
                category = "trending",
                platforms = platforms,
                page = page,
                forceRefresh = forceRefresh,
                fetchMirror = { cachedDataSource.getCachedTrendingRepos(it, forceRefresh) },
                baseQuery = "stars:>50 archived:false pushed:>=$thirtyDaysAgo",
                sort = "stars",
            ),
        )
    }

    override fun getHotReleaseRepositories(
        platforms: Set<DiscoveryPlatform>,
        page: Int,
        forceRefresh: Boolean,
    ): Flow<PaginatedDiscoveryRepositories> {
        val fourteenDaysAgo =
            Clock.System
                .now()
                .minus(14.days)
                .toLocalDateTime(TimeZone.UTC)
                .date
        return loadCategoryFlow(
            CategoryFlowSpec(
                category = "hot_release",
                platforms = platforms,
                page = page,
                forceRefresh = forceRefresh,
                fetchMirror = { cachedDataSource.getCachedHotReleaseRepos(it, forceRefresh) },
                baseQuery = "stars:>10 archived:false pushed:>=$fourteenDaysAgo",
                sort = "updated",
            ),
        )
    }

    override fun getMostPopular(
        platforms: Set<DiscoveryPlatform>,
        page: Int,
        forceRefresh: Boolean,
    ): Flow<PaginatedDiscoveryRepositories> {
        val sixMonthsAgo =
            Clock.System
                .now()
                .minus(180.days)
                .toLocalDateTime(TimeZone.UTC)
                .date
        val oneYearAgo =
            Clock.System
                .now()
                .minus(365.days)
                .toLocalDateTime(TimeZone.UTC)
                .date
        return loadCategoryFlow(
            CategoryFlowSpec(
                category = "most_popular",
                platforms = platforms,
                page = page,
                forceRefresh = forceRefresh,
                fetchMirror = { cachedDataSource.getCachedMostPopularRepos(it, forceRefresh) },
                baseQuery = "stars:>1000 archived:false created:<$sixMonthsAgo pushed:>=$oneYearAgo",
                sort = "stars",
            ),
        )
    }

    private fun loadCategoryFlow(spec: CategoryFlowSpec): Flow<PaginatedDiscoveryRepositories> =
        flow {
            if (spec.page == 1) {
                logger.debug("Attempting to load cached ${spec.category} repositories (forceRefresh=${spec.forceRefresh})...")
                val cachedData = loadCachedReposForSet(spec.platforms, spec.fetchMirror)
                if (cachedData != null && cachedData.repositories.isNotEmpty()) {
                    logger.debug("Using mirror cached data: ${cachedData.repositories.size} repos")
                    val result =
                        PaginatedDiscoveryRepositories(
                            repos = cachedData.repositories.map { it.toGithubRepoSummary() },
                            hasMore = false,
                            nextPageIndex = 2,
                        )
                    cacheManager.put(cacheKey(spec.category, spec.platforms, spec.page), result, HOME_REPOS)
                    emit(result)
                    return@flow
                }
            }

            if (!spec.forceRefresh) {
                val localCached =
                    cacheManager.get<PaginatedDiscoveryRepositories>(cacheKey(spec.category, spec.platforms, spec.page))
                if (localCached != null && localCached.repos.isNotEmpty()) {
                    logger.debug("Using locally cached ${spec.category} repos: ${localCached.repos.size}")
                    emit(localCached)
                    return@flow
                }
            }

            emitSearchWithStaleFallback(
                searchFlow =
                    searchReposWithInstallersFlow(
                        SearchReposSpec(
                            platforms = spec.platforms,
                            baseQuery = spec.baseQuery,
                            sort = spec.sort,
                            startPage = spec.page,
                            category = spec.category,
                            userInitiated = spec.forceRefresh,
                        ),
                    ),
                staleKey = cacheKey(spec.category, spec.platforms, spec.page),
                label = spec.category,
            )
        }.flowOn(Dispatchers.IO)

    override fun getTopicRepositories(
        topic: zed.rainxch.home.domain.model.TopicCategory,
        platforms: Set<DiscoveryPlatform>,
        forceRefresh: Boolean,
    ): Flow<PaginatedDiscoveryRepositories> =
        flow {
            val cachedData =
                loadCachedReposForSet(platforms) {
                    cachedDataSource.getCachedTopicRepos(topic, it, forceRefresh)
                }

            if (cachedData != null && cachedData.repositories.isNotEmpty()) {
                logger.debug("Using cached topic data for ${topic.name}: ${cachedData.repositories.size} repos")

                val repos = cachedData.repositories.map { it.toGithubRepoSummary() }
                emit(
                    PaginatedDiscoveryRepositories(
                        repos = repos,
                        hasMore = false,
                        nextPageIndex = 2,
                    ),
                )
            }
        }.flowOn(Dispatchers.IO)

    override fun searchByTopic(
        searchKeywords: String,
        platforms: Set<DiscoveryPlatform>,
        page: Int,
        forceRefresh: Boolean,
    ): Flow<PaginatedDiscoveryRepositories> =
        flow {
            val cacheCategory = "topic_${searchKeywords.hashCode()}"
            if (!forceRefresh) {
                val localCached =
                    cacheManager.get<PaginatedDiscoveryRepositories>(
                        cacheKey(
                            category = cacheCategory,
                            requestedPlatforms = platforms,
                            page = page,
                        ),
                    )
                if (localCached != null && localCached.repos.isNotEmpty()) {
                    logger.debug("Using cached topic repos: ${localCached.repos.size}")
                    emit(localCached)
                    return@flow
                }
            }

            emitSearchWithStaleFallback(
                searchFlow =
                    searchReposWithInstallersFlow(
                        SearchReposSpec(
                            platforms = platforms,
                            baseQuery = "$searchKeywords in:name,description,topics stars:>10 archived:false",
                            sort = "stars",
                            startPage = page,
                            category = cacheCategory,
                            userInitiated = forceRefresh,
                        ),
                    ),
                staleKey = cacheKey(cacheCategory, platforms, page),
                label = cacheCategory,
            )
        }.flowOn(Dispatchers.IO)

    @Suppress("ThrowsCount", "TooGenericExceptionCaught", "ReturnCount")
    private suspend fun FlowCollector<PaginatedDiscoveryRepositories>.emitSearchWithStaleFallback(
        searchFlow: Flow<PaginatedDiscoveryRepositories>,
        staleKey: String,
        label: String,
    ) {
        var emitted = false
        try {
            searchFlow.onEach { emitted = true }.collect { emit(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RateLimitException) {
            if (emitted) return
            if (!emitStaleSearchOrNull(staleKey, label)) throw e
        } catch (e: GatewayAccessDeniedException) {
            if (emitted) return
            if (!emitStaleSearchOrNull(staleKey, label)) throw e
        } catch (e: Exception) {
            if (emitted) return
            if (!emitStaleSearchOrNull(staleKey, label)) throw e
        }
    }

    private suspend fun FlowCollector<PaginatedDiscoveryRepositories>.emitStaleSearchOrNull(
        staleKey: String,
        label: String,
    ): Boolean {
        val stale =
            cacheManager
                .getStale<PaginatedDiscoveryRepositories>(staleKey)
                ?.takeIf { it.repos.isNotEmpty() }
                ?: return false
        logger.debug("Using stale $label cache after search failure")
        emit(stale)
        return true
    }

    private fun searchReposWithInstallersFlow(spec: SearchReposSpec): Flow<PaginatedDiscoveryRepositories> =
        flow {
            val results = mutableListOf<GithubRepoSummary>()
            var currentApiPage = spec.startPage
            val semaphore = Semaphore(networkRunner.batchConcurrencyCap())
            var pagesFetchedCount = 0
            var lastEmittedCount = 0

            val query = buildSimplifiedQuery(spec.baseQuery, spec.platforms)
            logger.debug("Query: $query | Sort: ${spec.sort} | Page: ${spec.startPage}")

            while (results.size < spec.desiredCount && pagesFetchedCount < MAX_SEARCH_PAGES) {
                currentCoroutineContext().ensureActive()
                val pageItems =
                    fetchSearchPage(
                        spec = spec,
                        query = query,
                        apiPage = currentApiPage,
                        canDegrade = results.isNotEmpty(),
                    ) ?: break
                if (pageItems.isEmpty()) break

                val verified =
                    verifyCandidates(
                        candidates = selectPlatformCandidates(pageItems),
                        semaphore = semaphore,
                        needed = (spec.desiredCount - results.size).coerceAtLeast(1),
                    )
                lastEmittedCount = appendAndEmitVerified(verified, results, lastEmittedCount, spec.desiredCount, currentApiPage)
                if (results.size >= spec.desiredCount || pageItems.size < SEARCH_PER_PAGE) break
                currentApiPage++
                pagesFetchedCount++
            }

            emitFinalSearchBatch(spec, results, lastEmittedCount, pagesFetchedCount, currentApiPage)
            if (results.isNotEmpty()) {
                val allResults =
                    PaginatedDiscoveryRepositories(
                        repos = results.toList(),
                        hasMore = pagesFetchedCount < MAX_SEARCH_PAGES && results.size >= spec.desiredCount,
                        nextPageIndex = currentApiPage + 1,
                    )
                cacheManager.put(
                    key = cacheKey(spec.category, spec.platforms, spec.startPage),
                    value = allResults,
                    ttlMillis = HOME_REPOS,
                )
                logger.debug("Cached ${results.size} repos for ${spec.category} page ${spec.startPage}")
            }
        }.flowOn(Dispatchers.IO)

    private suspend fun kotlinx.coroutines.flow.FlowCollector<PaginatedDiscoveryRepositories>.appendAndEmitVerified(
        verified: List<GithubRepoSummary>,
        results: MutableList<GithubRepoSummary>,
        initialEmittedCount: Int,
        desiredCount: Int,
        currentApiPage: Int,
    ): Int {
        var lastEmitted = initialEmittedCount
        for (repo in verified) {
            results.add(repo)
            if (results.size % EMIT_BATCH_SIZE == 0 || results.size >= desiredCount) {
                val batch = results.subList(lastEmitted, results.size).toList()
                if (batch.isNotEmpty()) {
                    emit(PaginatedDiscoveryRepositories(batch, hasMore = true, nextPageIndex = currentApiPage + 1))
                    lastEmitted = results.size
                }
            }
            if (results.size >= desiredCount) break
        }
        return lastEmitted
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun fetchSearchPage(
        spec: SearchReposSpec,
        query: String,
        apiPage: Int,
        canDegrade: Boolean,
    ): List<GithubRepoNetworkModel>? =
        try {
            val searchTraffic =
                if (apiPage == 1) NetworkTrafficClass.InteractiveUi else NetworkTrafficClass.BatchScan
            val demand =
                if (searchTraffic == NetworkTrafficClass.InteractiveUi) {
                    TaskDemand.ForegroundNeeded
                } else {
                    TaskDemand.NormalProgress
                }
            networkRunner
                .runGithubResult(
                    owner = OWNER,
                    operationId = "home-search:${spec.category}:$apiPage",
                    source = NetworkSource.Search,
                    trafficClass = searchTraffic,
                    demand = demand,
                    userInitiated = spec.userInitiated && apiPage == 1,
                ) {
                    httpClient.executeRequest<GithubRepoSearchResponse> {
                        get("/search/repositories") {
                            parameter("q", query)
                            parameter("sort", spec.sort)
                            parameter("order", spec.order)
                            parameter("per_page", SEARCH_PER_PAGE)
                            parameter("page", apiPage)
                        }
                    }
                }.getOrThrow()
                .items
        } catch (e: CancellationException) {
            throw e
        } catch (e: GatewayAccessDeniedException) {
            throw e
        } catch (e: RateLimitException) {
            logger.error("Rate limited during search")
            if (canDegrade) null else throw e
        } catch (e: HttpStatusException) {
            if (e.isRateLimitedResponse) {
                val rateLimit = e.toRateLimitExceptionOrNull()
                logger.error("Rate limited during search")
                if (!canDegrade) throw (rateLimit ?: e)
                return null
            }
            logger.error("Search failed: ${e.message}")
            if (canDegrade) null else throw e
        } catch (e: Exception) {
            logger.error("Search failed: ${e.message}")
            if (canDegrade) null else throw e
        }

    private fun selectPlatformCandidates(items: List<GithubRepoNetworkModel>): List<GithubRepoNetworkModel> =
        items
            .map { repo -> repo to calculatePlatformScore(repo) }
            .filter { it.second > 0 }
            .take(MAX_CANDIDATES_PER_PAGE)
            .map { it.first }

    @Suppress("LoopWithTooManyJumpStatements")
    private suspend fun verifyCandidates(
        candidates: List<GithubRepoNetworkModel>,
        semaphore: Semaphore,
        needed: Int,
    ): List<GithubRepoSummary> {
        val verified = mutableListOf<GithubRepoSummary>()
        for (batch in candidates.chunked(CANDIDATE_VERIFY_BATCH_SIZE)) {
            if (verified.size >= needed) break
            val batchVerified =
                coroutineScope {
                    batch
                        .map { repo ->
                            async {
                                semaphore.withPermit {
                                    withTimeoutOrNull(VERIFY_TIMEOUT_MS.milliseconds) {
                                        checkRepoHasInstallers(repo)
                                    }
                                }
                            }
                        }.awaitAll()
                        .filterNotNull()
                }
            verified += batchVerified
            if (verified.size >= needed) break
        }
        return verified
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<PaginatedDiscoveryRepositories>.emitFinalSearchBatch(
        spec: SearchReposSpec,
        results: List<GithubRepoSummary>,
        lastEmittedCount: Int,
        pagesFetchedCount: Int,
        currentApiPage: Int,
    ) {
        if (results.size > lastEmittedCount) {
            val finalBatch = results.subList(lastEmittedCount, results.size).toList()
            val finalHasMore = pagesFetchedCount < MAX_SEARCH_PAGES && results.size >= spec.desiredCount
            emit(
                PaginatedDiscoveryRepositories(
                    repos = finalBatch,
                    hasMore = finalHasMore,
                    nextPageIndex = if (finalHasMore) currentApiPage + 1 else currentApiPage,
                ),
            )
        } else if (results.isEmpty()) {
            emit(PaginatedDiscoveryRepositories(emptyList(), hasMore = false, nextPageIndex = currentApiPage))
        }
    }

    private fun buildSimplifiedQuery(
        baseQuery: String,
        requestedPlatforms: Set<DiscoveryPlatform>,
    ): String {
        val effective = requestedPlatforms.normalize()
        if (effective.isEmpty()) return baseQuery

        val topics =
            effective
                .mapNotNull { it.toQueryTopic() }
                .distinct()

        return when {
            topics.isEmpty() -> baseQuery
            topics.size == 1 -> "$baseQuery topic:${topics.first()}"
            else -> topics.joinToString(separator = " OR ") { "($baseQuery topic:$it)" }
        }
    }

    private fun DiscoveryPlatform.toQueryTopic(): String? =
        when (this) {
            DiscoveryPlatform.All -> null
            DiscoveryPlatform.Android -> "android"
            DiscoveryPlatform.Windows -> "desktop"
            DiscoveryPlatform.Macos -> "macos"
            DiscoveryPlatform.Ios -> "ios"
            DiscoveryPlatform.Linux -> "linux"
        }

    private fun Set<DiscoveryPlatform>.normalize(): Set<DiscoveryPlatform> {
        if (contains(DiscoveryPlatform.All)) return emptySet()
        val real = filter { it != DiscoveryPlatform.All }.toSet()
        return if (real.size == DiscoveryPlatform.entries.size) emptySet() else real
    }

    private fun calculatePlatformScore(repo: GithubRepoNetworkModel): Int {
        var score = 5
        val topics = repo.topics.orEmpty().map { it.lowercase() }
        val language = repo.language?.lowercase()
        val desc = repo.description?.lowercase() ?: ""

        when (devicePlatform) {
            Platform.ANDROID -> {
                if (topics.contains("android")) score += 10
                if (topics.contains("mobile")) score += 5
                if (language == "kotlin" || language == "java") score += 5
                if (desc.contains("android") || desc.contains("apk")) score += 3
            }

            Platform.WINDOWS, Platform.MACOS, Platform.LINUX -> {
                if (topics.any {
                        it in
                            setOf(
                                "desktop",
                                "electron",
                                "app",
                                "gui",
                                "compose-desktop",
                            )
                    }
                ) {
                    score += 10
                }
                if (topics.contains("cross-platform") || topics.contains("multiplatform")) score += 8
                if (language in setOf("kotlin", "c++", "rust", "c#", "swift", "dart")) score += 5
                if (desc.contains("desktop") || desc.contains("application")) score += 3
            }
        }

        return score
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "ReturnCount", "ThrowsCount")
    private suspend fun checkRepoHasInstallers(repo: GithubRepoNetworkModel): GithubRepoSummary? {
        return try {
            val allReleases =
                networkRunner
                    .runGithubResult(
                        owner = OWNER,
                        operationId = "home-releases:${repo.owner.login}/${repo.name}",
                        source = NetworkSource.Browse,
                        trafficClass = NetworkTrafficClass.BatchScan,
                        demand = TaskDemand.SpareCapacityOnly,
                    ) {
                        httpClient.executeRequest<List<GithubReleaseNetworkModel>> {
                            get("/repos/${repo.owner.login}/${repo.name}/releases") {
                                header("Accept", "application/vnd.github.v3+json")
                                parameter("per_page", 10)
                            }
                        }
                    }.getOrElse { error ->
                        if (error is HttpStatusException && error.isRateLimitedResponse) {
                            throw error.toRateLimitExceptionOrNull()!!
                        }
                        return null
                    }

            val stableRelease =
                allReleases.firstOrNull {
                    it.draft != true && it.prerelease != true
                }

            if (stableRelease == null || stableRelease.assets.isEmpty()) {
                return null
            }

            val relevantAssets =
                stableRelease.assets.filter { asset ->
                    val name = asset.name.lowercase()
                    when (devicePlatform) {
                        Platform.ANDROID -> {
                            name.endsWith(".apk")
                        }

                        Platform.WINDOWS -> {
                            isWindowsInstaller(name)
                        }

                        Platform.MACOS -> {
                            name.endsWith(".dmg") || name.endsWith(".pkg")
                        }

                        Platform.LINUX -> {
                            isLinuxInstaller(name)
                        }
                    }
                }

            if (relevantAssets.isNotEmpty()) {
                repo.toSummary()
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GatewayAccessDeniedException) {
            throw e
        } catch (e: RateLimitException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    @Serializable
    private data class GithubReleaseNetworkModel(
        val assets: List<AssetNetworkModel>,
        val draft: Boolean? = null,
        val prerelease: Boolean? = null,
        @SerialName("published_at") val publishedAt: String? = null,
    )

    @Serializable
    private data class AssetNetworkModel(
        val name: String,
    )

    override suspend fun getRepositoryById(id: Long): GithubRepoSummary? {
        val cacheKey = "home:repo_id:$id"
        cacheManager.get<GithubRepoSummary>(cacheKey)?.let { return it }
        return try {
            val result =
                networkRunner
                    .runGithubResult(
                        owner = OWNER,
                        operationId = "home-repo-id:$id",
                        source = NetworkSource.Browse,
                        trafficClass = NetworkTrafficClass.InteractiveUi,
                        demand = TaskDemand.ForegroundNeeded,
                    ) {
                        httpClient.executeRequest<RepoByIdNetwork> {
                            get("/repositories/$id") {
                                header("Accept", "application/vnd.github+json")
                            }
                        }
                    }.getOrThrow()
                    .toSummary()
            cacheManager.put(cacheKey, result, HOME_REPOS)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: GatewayAccessDeniedException) {
            cacheManager.getStale<GithubRepoSummary>(cacheKey)?.let { return it }
            throw e
        } catch (e: Throwable) {
            cacheManager.getStale<GithubRepoSummary>(cacheKey)?.let { return it }
            logger.warn("getRepositoryById($id) failed: ${e.message}")
            null
        }
    }

    private fun RepoByIdNetwork.toSummary(): GithubRepoSummary =
        GithubRepoSummary(
            id = id,
            name = name,
            fullName = fullName,
            owner =
                GithubUser(
                    id = owner.id,
                    login = owner.login,
                    avatarUrl = owner.avatarUrl,
                    htmlUrl = owner.htmlUrl,
                ),
            description = description,
            defaultBranch = defaultBranch,
            htmlUrl = htmlUrl,
            stargazersCount = stars,
            forksCount = forks,
            language = language,
            topics = topics.orEmpty(),
            releasesUrl = "https://api.github.com/repos/$fullName/releases{/id}",
            updatedAt = updatedAt,
            isPrivate = private,
        )

    private companion object {
        const val OWNER = "HomeRepository"
        const val SEARCH_PER_PAGE = 100
        const val MAX_SEARCH_PAGES = 5
        const val MAX_CANDIDATES_PER_PAGE = 50
        const val CANDIDATE_VERIFY_BATCH_SIZE = 12
        const val EMIT_BATCH_SIZE = 3
        const val VERIFY_TIMEOUT_MS = 5000L
    }
}

private fun HttpStatusException.toRateLimitExceptionOrNull(): RateLimitException? {
    if (!isRateLimitedResponse) return null
    return RateLimitException(
        rateLimitInfo =
            RateLimitInfo(
                limit = limit ?: 0,
                remaining = remaining ?: 0,
                resetTimestamp = resetEpochSeconds ?: 0L,
                resource = "search",
                retryAfterSeconds = retryAfterSeconds,
                serverDateHeader = httpDateHeader,
                retryAfterHeader = retryAfterHeader,
            ),
    )
}
