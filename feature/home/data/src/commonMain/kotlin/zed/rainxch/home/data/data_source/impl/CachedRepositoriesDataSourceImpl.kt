package zed.rainxch.home.data.data_source.impl

import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.DiscoveryAuxClientProvider
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.NO_MIRROR_REWRITE
import zed.rainxch.core.data.network.OFFLINE_MIRROR_BASE
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.home.data.data_source.CachedRepositoriesDataSource
import zed.rainxch.home.data.dto.CachedGithubRepoSummary
import zed.rainxch.home.data.dto.CachedRepoResponse
import zed.rainxch.home.data.mappers.toCachedGithubRepoSummary
import zed.rainxch.home.domain.model.HomeCategory
import zed.rainxch.home.domain.model.TopicCategory
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

class CachedRepositoriesDataSourceImpl(
    private val backendApiClient: BackendApiClient,
    private val auxClientProvider: DiscoveryAuxClientProvider,
    private val logger: KomiStoreLogger,
    private val gateway: NetworkGateway? = null,
) : CachedRepositoriesDataSource {
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    private val networkRunner = GatewayNetworkRunner(gateway)
    private val cacheMutex = Mutex()
    private val memoryCache = mutableMapOf<CacheKey, CacheEntry>()
    private val topicMemoryCache = mutableMapOf<TopicCacheKey, CacheEntry>()

    private data class CacheEntry(
        val data: CachedRepoResponse,
        val fetchedAt: Instant,
    )

    override suspend fun getCachedTrendingRepos(
        platform: DiscoveryPlatform,
        forceRefresh: Boolean,
    ): CachedRepoResponse? = fetchCachedReposForCategory(platform, HomeCategory.TRENDING, forceRefresh)

    override suspend fun getCachedHotReleaseRepos(
        platform: DiscoveryPlatform,
        forceRefresh: Boolean,
    ): CachedRepoResponse? = fetchCachedReposForCategory(platform, HomeCategory.HOT_RELEASE, forceRefresh)

    override suspend fun getCachedMostPopularRepos(
        platform: DiscoveryPlatform,
        forceRefresh: Boolean,
    ): CachedRepoResponse? = fetchCachedReposForCategory(platform, HomeCategory.MOST_POPULAR, forceRefresh)

    override suspend fun getCachedTopicRepos(
        topic: TopicCategory,
        platform: DiscoveryPlatform,
        forceRefresh: Boolean,
    ): CachedRepoResponse? {
        val topicCacheKey = TopicCacheKey(topic, platform)
        val cachedHit =
            if (!forceRefresh) {
                val cached = cacheMutex.withLock { topicMemoryCache[topicCacheKey] }
                cached?.takeIf { Clock.System.now() - it.fetchedAt < CACHE_TTL }?.data
            } else {
                null
            }
        if (cachedHit != null) return cachedHit

        val backendResult = fetchTopicFromBackend(topic, platform, forceRefresh)
        return if (backendResult != null) {
            cacheMutex.withLock {
                topicMemoryCache[topicCacheKey] =
                    CacheEntry(data = backendResult, fetchedAt = Clock.System.now())
            }
            backendResult
        } else {
            logger.debug("Backend failed for topic $topicCacheKey, falling back to GitHub raw JSON")
            fetchTopicFromFallback(topic, platform, topicCacheKey, forceRefresh)
        }
    }

    private suspend fun fetchCachedReposForCategory(
        platform: DiscoveryPlatform,
        category: HomeCategory,
        forceRefresh: Boolean,
    ): CachedRepoResponse? {
        val cacheKey = CacheKey(platform, category)
        val cachedHit =
            if (!forceRefresh) {
                val cached = cacheMutex.withLock { memoryCache[cacheKey] }
                cached?.takeIf { Clock.System.now() - it.fetchedAt < CACHE_TTL }?.data
            } else {
                null
            }
        if (cachedHit != null) return cachedHit

        val backendResult = fetchCategoryFromBackend(category, platform, forceRefresh)
        return if (backendResult != null) {
            cacheMutex.withLock {
                memoryCache[cacheKey] =
                    CacheEntry(data = backendResult, fetchedAt = Clock.System.now())
            }
            backendResult
        } else {
            logger.debug("Backend failed for $cacheKey, falling back to GitHub raw JSON")
            fetchCategoryFromFallback(category, platform, cacheKey, forceRefresh)
        }
    }

    private suspend fun fetchCategoryFromBackend(
        category: HomeCategory,
        platform: DiscoveryPlatform,
        forceRefresh: Boolean,
    ): CachedRepoResponse? {
        val categorySlug =
            when (category) {
                HomeCategory.TRENDING -> "trending"
                HomeCategory.HOT_RELEASE -> "new-releases"
                HomeCategory.MOST_POPULAR -> "most-popular"
            }

        if (platform == DiscoveryPlatform.All) {
            return fetchAllPlatformsFromBackend(categorySlug, forceRefresh)
        }

        val platformSlug = platform.toApiSlug()
        val repos =
            platformSlug?.let { slug ->
                networkRunner
                    .runBackendResult(
                        owner = OWNER,
                        operationId = "home-cat:$categorySlug:$slug",
                        source = NetworkSource.Browse,
                        trafficClass = NetworkTrafficClass.InteractiveUi,
                        demand = TaskDemand.ForegroundNeeded,
                        userInitiated = forceRefresh,
                    ) {
                        backendApiClient.getCategory(categorySlug, slug)
                    }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
            }
        return if (platformSlug != null && repos != null) {
            logger.debug("Backend returned ${repos.size} repos for $categorySlug/$platformSlug")
            CachedRepoResponse(
                category = categorySlug,
                platform = platformSlug,
                lastUpdated = "",
                totalCount = repos.size,
                repositories = repos.map { it.toCachedGithubRepoSummary(platform) },
            )
        } else {
            null
        }
    }

    private suspend fun fetchAllPlatformsFromBackend(
        categorySlug: String,
        forceRefresh: Boolean,
    ): CachedRepoResponse? = withContext(Dispatchers.IO) {
        val platforms = listOf("android", "windows", "macos", "linux")
        val responses = coroutineScope {
            platforms.map { plat ->
                async {
                    val r =
                        networkRunner.runBackendResult(
                            owner = OWNER,
                            operationId = "home-cat:$categorySlug:$plat",
                            source = NetworkSource.Browse,
                            trafficClass = NetworkTrafficClass.InteractiveUi,
                            demand = TaskDemand.ForegroundNeeded,
                            userInitiated = forceRefresh,
                        ) {
                            backendApiClient.getCategory(categorySlug, plat)
                        }
                    r.getOrNull()?.map { it.toCachedGithubRepoSummary() }
                }
            }.awaitAll().filterNotNull()
        }

        if (responses.isEmpty() || responses.size < platforms.size) return@withContext null

        val merged = responses
            .asSequence()
            .flatten()
            .groupBy { it.id }
            .values
            .map { duplicates ->
                duplicates.reduce { acc, repo ->
                    acc.copy(
                        availablePlatforms = (acc.availablePlatforms + repo.availablePlatforms).distinct(),
                        trendingScore = listOfNotNull(acc.trendingScore, repo.trendingScore).maxOrNull(),
                        popularityScore = listOfNotNull(acc.popularityScore, repo.popularityScore).maxOrNull(),
                        latestReleaseDate = listOfNotNull(acc.latestReleaseDate, repo.latestReleaseDate).maxOrNull(),
                    )
                }
            }
            .sortedWith(
                compareByDescending<CachedGithubRepoSummary> { it.trendingScore }
                    .thenByDescending { it.popularityScore }
                    .thenByDescending { it.latestReleaseDate },
            )
            .toList()

        logger.debug("Backend returned ${merged.size} merged repos for $categorySlug/all")
        CachedRepoResponse(
            category = categorySlug,
            platform = "all",
            lastUpdated = "",
            totalCount = merged.size,
            repositories = merged,
        )
    }

    private suspend fun fetchTopicFromBackend(
        topic: TopicCategory,
        platform: DiscoveryPlatform,
        forceRefresh: Boolean,
    ): CachedRepoResponse? {
        val topicSlug = topic.toApiSlug()
        if (platform == DiscoveryPlatform.All) {
            return fetchAllPlatformsTopicFromBackend(topicSlug, forceRefresh)
        }

        val platformSlug = platform.toApiSlug()
        val repos =
            platformSlug?.let { slug ->
                networkRunner
                    .runBackendResult(
                        owner = OWNER,
                        operationId = "home-topic:$topicSlug:$slug",
                        source = NetworkSource.Browse,
                        trafficClass = NetworkTrafficClass.InteractiveUi,
                        demand = TaskDemand.ForegroundNeeded,
                        userInitiated = forceRefresh,
                    ) {
                        backendApiClient.getTopic(topicSlug, slug)
                    }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
            }
        return if (platformSlug != null && repos != null) {
            logger.debug("Backend returned ${repos.size} repos for topic $topicSlug/$platformSlug")
            CachedRepoResponse(
                category = "topic",
                platform = platformSlug,
                lastUpdated = "",
                totalCount = repos.size,
                repositories = repos.map { it.toCachedGithubRepoSummary(platform) },
            )
        } else {
            null
        }
    }

    private suspend fun fetchAllPlatformsTopicFromBackend(
        topicSlug: String,
        forceRefresh: Boolean,
    ): CachedRepoResponse? = withContext(Dispatchers.IO) {
        val platforms = listOf("android", "windows", "macos", "linux")
        val responses = coroutineScope {
            platforms.map { plat ->
                async {
                    networkRunner
                        .runBackendResult(
                            owner = OWNER,
                            operationId = "home-topic:$topicSlug:$plat",
                            source = NetworkSource.Browse,
                            trafficClass = NetworkTrafficClass.InteractiveUi,
                            demand = TaskDemand.ForegroundNeeded,
                            userInitiated = forceRefresh,
                        ) {
                            backendApiClient.getTopic(topicSlug, plat)
                        }.getOrNull()
                        ?.map { it.toCachedGithubRepoSummary() }
                }
            }.awaitAll().filterNotNull()
        }

        if (responses.isEmpty() || responses.size < platforms.size) return@withContext null

        val merged = responses
            .asSequence()
            .flatten()
            .groupBy { it.id }
            .values
            .map { duplicates ->
                duplicates.reduce { acc, repo ->
                    acc.copy(
                        availablePlatforms = (acc.availablePlatforms + repo.availablePlatforms).distinct(),
                        latestReleaseDate = listOfNotNull(acc.latestReleaseDate, repo.latestReleaseDate).maxOrNull(),
                    )
                }
            }
            .sortedByDescending { it.stargazersCount }
            .toList()

        logger.debug("Backend returned ${merged.size} merged repos for topic $topicSlug/all")
        CachedRepoResponse(
            category = "topic",
            platform = "all",
            lastUpdated = "",
            totalCount = merged.size,
            repositories = merged,
        )
    }

    private suspend fun fetchCategoryFromFallback(
        category: HomeCategory,
        platform: DiscoveryPlatform,
        cacheKey: CacheKey,
        forceRefresh: Boolean,
    ): CachedRepoResponse? =
        withContext(Dispatchers.IO) {
            val paths = fallbackPathsForCategory(category)
            val responses =
                coroutineScope {
                    paths.map { path -> async { fetchFallbackFile(path, forceRefresh) } }.awaitAll().filterNotNull()
                }
            if (responses.isEmpty()) {
                logger.error("All fallback mirrors failed for $cacheKey")
                return@withContext null
            }

            val merged = mergeCategoryFallbackResponses(responses, platform)
            if (responses.size == paths.size) {
                cacheMutex.withLock {
                    memoryCache[cacheKey] =
                        CacheEntry(data = merged, fetchedAt = Clock.System.now())
                }
            }
            merged
        }

    private fun fallbackPathsForCategory(category: HomeCategory): List<String> {
        val slug =
            when (category) {
                HomeCategory.TRENDING -> "trending"
                HomeCategory.HOT_RELEASE -> "new-releases"
                HomeCategory.MOST_POPULAR -> "most-popular"
            }
        return listOf("android", "windows", "macos", "linux").map { "cached-data/$slug/$it.json" }
    }

    private fun mergeCategoryFallbackResponses(
        responses: List<CachedRepoResponse>,
        platform: DiscoveryPlatform,
    ): CachedRepoResponse {
        val allMergedRepos =
            responses
                .asSequence()
                .flatMap { it.repositories.asSequence() }
                .groupBy { it.id }
                .values
                .map { duplicates ->
                    duplicates.reduce { acc, repo ->
                        acc.copy(
                            availablePlatforms = (acc.availablePlatforms + repo.availablePlatforms).distinct(),
                            trendingScore = listOfNotNull(acc.trendingScore, repo.trendingScore).maxOrNull(),
                            popularityScore = listOfNotNull(acc.popularityScore, repo.popularityScore).maxOrNull(),
                            latestReleaseDate = listOfNotNull(acc.latestReleaseDate, repo.latestReleaseDate).maxOrNull(),
                        )
                    }
                }.sortedWith(
                    compareByDescending<CachedGithubRepoSummary> { it.trendingScore }
                        .thenByDescending { it.popularityScore }
                        .thenByDescending { it.latestReleaseDate },
                )

        val filteredRepos =
            when (platform) {
                DiscoveryPlatform.All -> allMergedRepos
                else -> allMergedRepos.filter { platform in it.availablePlatforms }
            }.toList()

        return CachedRepoResponse(
            category = responses.first().category,
            platform = platform.name.lowercase(),
            lastUpdated = responses.maxOf { it.lastUpdated },
            totalCount = filteredRepos.size,
            repositories = filteredRepos,
        )
    }

    private suspend fun fetchTopicFromFallback(
        topic: TopicCategory,
        platform: DiscoveryPlatform,
        topicCacheKey: TopicCacheKey,
        forceRefresh: Boolean,
    ): CachedRepoResponse? = withContext(Dispatchers.IO) {
        val topicFolder = topic.toApiSlug()

        val paths = listOf(
            "cached-data/topics/$topicFolder/android.json",
            "cached-data/topics/$topicFolder/windows.json",
            "cached-data/topics/$topicFolder/macos.json",
            "cached-data/topics/$topicFolder/linux.json",
        )

        val responses = coroutineScope {
            paths.map { path ->
                async {
                    fetchFallbackFile(path, forceRefresh)
                }
            }.awaitAll().filterNotNull()
        }

        if (responses.isEmpty()) {
            logger.error("All fallback topic mirrors failed for $topicCacheKey")
            return@withContext null
        }

        val allMergedRepos = responses
            .asSequence()
            .flatMap { it.repositories.asSequence() }
            .groupBy { it.id }
            .values
            .map { duplicates ->
                duplicates.reduce { acc, repo ->
                    acc.copy(
                        availablePlatforms = (acc.availablePlatforms + repo.availablePlatforms).distinct(),
                        latestReleaseDate = listOfNotNull(acc.latestReleaseDate, repo.latestReleaseDate).maxOrNull(),
                    )
                }
            }
            .sortedByDescending { it.stargazersCount }

        val filteredRepos = when (platform) {
            DiscoveryPlatform.All -> allMergedRepos
            else -> allMergedRepos.filter { platform in it.availablePlatforms }
        }.toList()

        val merged = CachedRepoResponse(
            category = "topic",
            platform = platform.name.lowercase(),
            lastUpdated = responses.maxOf { it.lastUpdated },
            totalCount = filteredRepos.size,
            repositories = filteredRepos,
        )

        if (responses.size == paths.size) {
            cacheMutex.withLock {
                topicMemoryCache[topicCacheKey] =
                    CacheEntry(data = merged, fetchedAt = Clock.System.now())
            }
        }

        merged
    }

    private suspend fun fetchFallbackFile(
        path: String,
        forceRefresh: Boolean,
    ): CachedRepoResponse? {
        val url = "$OFFLINE_MIRROR_BASE/$path"
        val filePlatform = when {
            path.contains("/android") -> DiscoveryPlatform.Android
            path.contains("/windows") -> DiscoveryPlatform.Windows
            path.contains("/macos") -> DiscoveryPlatform.Macos
            path.contains("/linux") -> DiscoveryPlatform.Linux
            else -> error("Unknown platform in path: $path")
        }
        return try {
            logger.debug("Fetching fallback: $url")
            val repoResponse = executeFallbackResponse(url, forceRefresh) ?: return null
            repoResponse.copy(
                repositories = repoResponse.repositories.map { repo ->
                    if (repo.availablePlatforms.isEmpty()) {
                        repo.copy(availablePlatforms = listOf(filePlatform))
                    } else {
                        repo
                    }
                },
            )
        } catch (e: SerializationException) {
            logger.error("Parse error from $url: ${e.message}")
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: GatewayAccessDeniedException) {
            throw e
        } catch (e: Exception) {
            logger.error("Error with $url: ${e.message}")
            null
        }
    }

    private suspend fun executeFallbackResponse(
        url: String,
        forceRefresh: Boolean,
    ): CachedRepoResponse? =
        networkRunner.runRawGithubHttp(
            rawUrl = url,
            sourcePrefix = "offline",
            owner = OWNER,
            operationId = "home-fallback:$url",
            source = NetworkSource.Browse,
            trafficClass = NetworkTrafficClass.InteractiveUi,
            demand = TaskDemand.ForegroundNeeded,
            userInitiated = forceRefresh,
            finalHopTimeoutMs = FALLBACK_REQUEST_TIMEOUT_MS,
            requestWithTimeout = { targetUrl, ttfbTimeoutMs ->
                auxClientProvider.client.prepareGet(targetUrl) {
                    attributes.put(NO_MIRROR_REWRITE, true)
                    timeout {
                        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                        connectTimeoutMillis = ttfbTimeoutMs.coerceAtMost(FALLBACK_CONNECT_TIMEOUT_MS)
                        socketTimeoutMillis = ttfbTimeoutMs
                    }
                }
            },
            decode = { response ->
                if (response.status.isSuccess()) {
                    json.decodeFromString<CachedRepoResponse>(response.bodyAsText())
                } else {
                    logger.error("HTTP ${response.status.value} from $url")
                    null
                }
            },
        )

    private fun DiscoveryPlatform.toApiSlug(): String? = when (this) {
        DiscoveryPlatform.Android -> "android"
        DiscoveryPlatform.Windows -> "windows"
        DiscoveryPlatform.Macos -> "macos"
        DiscoveryPlatform.Linux -> "linux"
        DiscoveryPlatform.Ios -> null 
        DiscoveryPlatform.All -> null
    }

    private fun TopicCategory.toApiSlug(): String = when (this) {
        TopicCategory.PRIVACY -> "privacy"
        TopicCategory.MEDIA -> "media"
        TopicCategory.PRODUCTIVITY -> "productivity"
        TopicCategory.NETWORKING -> "networking"
        TopicCategory.DEV_TOOLS -> "dev-tools"
    }

    private companion object {
        private const val FALLBACK_REQUEST_TIMEOUT_MS = 10_000L
        private const val FALLBACK_CONNECT_TIMEOUT_MS = 5_000L
        private val CACHE_TTL = 1.hours
        private const val OWNER = "CachedRepositoriesDataSource"
    }

    private data class CacheKey(
        val platform: DiscoveryPlatform,
        val category: HomeCategory,
    )

    private data class TopicCacheKey(
        val topic: TopicCategory,
        val platform: DiscoveryPlatform,
    )
}
