package zed.rainxch.feed.data.repository

import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.dto.BackendFeedResponse
import zed.rainxch.core.data.dto.BackendOfflineFeedResponse
import zed.rainxch.core.data.mappers.toSummary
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
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.feed.data.mappers.toApiSlug
import zed.rainxch.feed.data.source.PersonalFeedSource
import zed.rainxch.feed.domain.model.FeedPage
import zed.rainxch.feed.domain.repository.FeedRepository
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

@Suppress("TooManyFunctions")
class FeedRepositoryImpl(
    private val backendApiClient: BackendApiClient,
    private val personalFeedSource: PersonalFeedSource,
    private val cacheManager: CacheManager,
    private val auxClientProvider: DiscoveryAuxClientProvider,
    private val logger: KomiStoreLogger,
    private val gateway: NetworkGateway? = null,
) : FeedRepository {
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    private val networkRunner = GatewayNetworkRunner(gateway)

    override suspend fun getFeed(
        platform: DiscoveryPlatform,
        page: Int,
        forceRefresh: Boolean,
    ): Result<FeedPage> =
        withContext(Dispatchers.IO) {
            if (page == 1) {
                orNull { personalFeedSource.load(platform, forceRefresh) }?.let { return@withContext Result.success(it) }
            }

            val slug = platform.toApiSlug()
            val token = slug ?: ALL_TOKEN
            val today = todayUtc()
            val readKey = cacheKey(token, page, today)

            if (!forceRefresh) {
                readCacheSafe(readKey)
                    ?.let { return@withContext Result.success(it.toFeedPage(fromCache = true, platform = platform)) }
            }

            networkRunner
                .runBackendResult(
                    owner = OWNER,
                    operationId = "feed:$token:$page",
                    source = NetworkSource.Browse,
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    demand = TaskDemand.ForegroundNeeded,
                    userInitiated = forceRefresh,
                ) {
                    backendApiClient.getFeed(slug, page)
                }.fold(
                    onSuccess = { response ->
                        val writeKey = cacheKey(token, page, response.rotation.ifBlank { today })
                        writeCacheSafe(writeKey, response)
                        Result.success(response.toFeedPage(fromCache = false, platform = platform))
                    },
                    onFailure = { error ->
                        readStaleCacheSafe(readKey)
                            ?.let { return@withContext Result.success(it.toFeedPage(fromCache = true, platform = platform)) }

                        if (page == 1) {
                            fetchOffline(platform, forceRefresh)?.let { return@withContext Result.success(it) }
                        }
                        Result.failure(error)
                    },
                )
        }

    override suspend fun markShown(repoIds: List<Long>) {
        orNull { personalFeedSource.markShown(repoIds) }
    }

    // Without the personal feed there is still the shared one.
    private suspend fun <T> orNull(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Personal feed failed", e)
            null
        }

    private suspend fun readCacheSafe(key: String): BackendFeedResponse? =
        try {
            cacheManager.get<BackendFeedResponse>(key)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private suspend fun readStaleCacheSafe(key: String): BackendFeedResponse? =
        try {
            cacheManager.getStale<BackendFeedResponse>(key)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private suspend fun writeCacheSafe(
        key: String,
        response: BackendFeedResponse,
    ) {
        try {
            cacheManager.put(key, response, CacheManager.FEED)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun fetchOffline(
        platform: DiscoveryPlatform,
        forceRefresh: Boolean,
    ): FeedPage? {
        val slugs =
            when (platform) {
                DiscoveryPlatform.All -> listOf("android", "windows", "macos", "linux")
                else -> listOfNotNull(platform.toApiSlug())
            }
        val responses =
            if (slugs.isEmpty()) {
                emptyList()
            } else {
                coroutineScope {
                    slugs.map { slug -> async { fetchOfflineFile(slug, forceRefresh) } }.awaitAll().filterNotNull()
                }
            }
        if (responses.isEmpty()) return null

        val merged = responses.flatMap { it.repositories }.distinctBy { it.id }
        return FeedPage(
            items = merged.map { it.toSummary(platform) },
            page = 1,
            hasMore = false,
            rotation = responses.firstOrNull()?.rotation.orEmpty(),
            fromCache = true,
            isOffline = true,
        )
    }

    private suspend fun fetchOfflineFile(
        slug: String,
        forceRefresh: Boolean,
    ): BackendOfflineFeedResponse? =
        try {
            val url = "$OFFLINE_MIRROR_BASE/cached-data/feed/$slug.json"
            executeOfflineGet(url, forceRefresh)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Feed offline fetch failed for $slug: ${e.message}")
            null
        }

    private suspend fun executeOfflineGet(
        url: String,
        forceRefresh: Boolean,
    ): BackendOfflineFeedResponse? =
        networkRunner.runRawGithubHttp(
            rawUrl = url,
            sourcePrefix = "offline",
            owner = OWNER,
            operationId = "feed-offline:$url",
            source = NetworkSource.Browse,
            trafficClass = NetworkTrafficClass.InteractiveUi,
            demand = TaskDemand.ForegroundNeeded,
            userInitiated = forceRefresh,
            finalHopTimeoutMs = OFFLINE_REQUEST_TIMEOUT_MS,
            requestWithTimeout = { targetUrl, ttfbTimeoutMs ->
                auxClientProvider.client.prepareGet(targetUrl) {
                    attributes.put(NO_MIRROR_REWRITE, true)
                    timeout {
                        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                        connectTimeoutMillis = ttfbTimeoutMs.coerceAtMost(OFFLINE_CONNECT_TIMEOUT_MS)
                        socketTimeoutMillis = ttfbTimeoutMs
                    }
                }
            },
            decode = { response ->
                if (response.status.isSuccess()) {
                    json.decodeFromString<BackendOfflineFeedResponse>(response.bodyAsText())
                } else {
                    logger.error("Feed offline fetch HTTP ${response.status.value} from $url")
                    null
                }
            },
        )

    private fun BackendFeedResponse.toFeedPage(
        fromCache: Boolean,
        platform: DiscoveryPlatform,
    ): FeedPage =
        FeedPage(
            items = items.map { it.toSummary(platform) },
            page = page,
            hasMore = hasMore,
            rotation = rotation,
            fromCache = fromCache,
        )

    private fun cacheKey(
        token: String,
        page: Int,
        rotation: String,
    ): String = "feed:$token:$page:$rotation"

    companion object {
        private const val ALL_TOKEN = "all"
        private const val OWNER = "FeedRepository"
        private const val OFFLINE_REQUEST_TIMEOUT_MS = 10_000L
        private const val OFFLINE_CONNECT_TIMEOUT_MS = 5_000L
    }
}

private fun todayUtc(): String =
    Clock.System
        .now()
        .toLocalDateTime(TimeZone.UTC)
        .date
        .toString()
