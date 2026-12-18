package zed.rainxch.feed.data.repository

import io.ktor.client.request.get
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
import zed.rainxch.feed.domain.model.FeedPage
import zed.rainxch.feed.domain.repository.FeedRepository
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
class FeedRepositoryImpl(
    private val backendApiClient: BackendApiClient,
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
        return if (responses.isEmpty()) {
            null
        } else {
            val merged = responses.flatMap { it.items }.distinctBy { it.id }
            FeedPage(
                items = merged.map { it.toSummary(platform) },
                page = 1,
                hasMore = false,
                rotation = responses.firstOrNull()?.rotation.orEmpty(),
                fromCache = true,
                isOffline = true,
            )
        }
    }

    private suspend fun fetchOfflineFile(
        slug: String,
        forceRefresh: Boolean,
    ): BackendFeedResponse? =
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
    ): BackendFeedResponse? =
        networkRunner.runRawGithubHttp(
            rawUrl = url,
            sourcePrefix = "offline",
            owner = OWNER,
            operationId = "feed-offline:$url",
            source = NetworkSource.Browse,
            trafficClass = NetworkTrafficClass.InteractiveUi,
            demand = TaskDemand.ForegroundNeeded,
            userInitiated = forceRefresh,
            request = { targetUrl ->
                auxClientProvider.client.get(targetUrl) {
                    attributes.put(NO_MIRROR_REWRITE, true)
                }
            },
            decode = { response ->
                if (response.status.isSuccess()) {
                    json.decodeFromString<BackendFeedResponse>(response.bodyAsText())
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
    }
}

private fun todayUtc(): String =
    Clock.System
        .now()
        .toLocalDateTime(TimeZone.UTC)
        .date
        .toString()

private fun DiscoveryPlatform.toApiSlug(): String? =
    when (this) {
        DiscoveryPlatform.Android -> "android"
        DiscoveryPlatform.Windows -> "windows"
        DiscoveryPlatform.Macos -> "macos"
        DiscoveryPlatform.Linux -> "linux"
        DiscoveryPlatform.Ios -> "ios"
        DiscoveryPlatform.All -> null
    }
