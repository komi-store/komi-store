package zed.rainxch.feed.data.source

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.dto.BackendFeedCandidatesResponse
import zed.rainxch.core.data.dto.BackendFeedTopicsResponse
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.feed.data.dto.FeedHandDto
import zed.rainxch.feed.data.mappers.toDomain
import zed.rainxch.feed.domain.model.FeedCandidate
import zed.rainxch.feed.domain.model.FeedPage
import zed.rainxch.feed.domain.model.FeedTaste
import zed.rainxch.feed.domain.model.ShownRepo
import zed.rainxch.feed.domain.util.FeedDealer
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

// Downloads the day's apps, the same list for everyone, and ranks them on the device.
class PersonalFeedSource(
    private val fetchCandidates: suspend (DiscoveryPlatform) -> Result<BackendFeedCandidatesResponse>,
    private val fetchTopics: suspend () -> Result<BackendFeedTopicsResponse>,
    private val loadTaste: suspend () -> FeedTaste,
    private val cacheManager: CacheManager,
    private val logger: KomiStoreLogger,
    private val clock: Clock = Clock.System,
) {
    private val mutex = Mutex()

    // The whole hand at once, so a category filters all of it. Dealt once a day or on a refresh.
    // Null when there is no hand and none can be dealt.
    suspend fun load(
        platform: DiscoveryPlatform,
        forceRefresh: Boolean,
    ): FeedPage? =
        withContext(Dispatchers.Default) {
            mutex.withLock {
                val key = "feed:hand:${platform.name}"
                val kept = cacheManager.get<FeedHandDto>(key)
                val isDealDue = forceRefresh || (kept?.day != today() && !isConnectionSlow())
                val dealt = if (isDealDue) deal(platform) else null
                dealt?.let { cacheManager.put(key, it, HAND_TTL) }
                (dealt ?: kept)?.toPage(fromCache = dealt == null)
            }
        }

    suspend fun markShown(repoIds: List<Long>) =
        withContext(Dispatchers.Default) {
            mutex.withLock {
                val today = today()
                val earlier = shown().filterValues { today - it.lastDay < FeedDealer.LONG_REST_DAYS }
                val new =
                    repoIds
                        .filter { earlier[it]?.lastDay != today }
                        .associateWith { ShownRepo(times = (earlier[it]?.times ?: 0) + 1, lastDay = today) }
                if (new.isNotEmpty()) cacheManager.put(SHOWN_KEY, earlier + new, SHOWN_TTL)
            }
        }

    private suspend fun deal(platform: DiscoveryPlatform): FeedHandDto? =
        coroutineScope {
            val taste = loadTaste()
            val topics = async { if (taste.interests.isEmpty()) emptyMap() else topics() }
            val hand =
                FeedDealer.deal(
                    candidates = candidates(platform).filter { it.repo.id !in taste.knownIds },
                    interests = taste.interests.map { it.copy(topics = topics.await()[it.repoId].orEmpty()) },
                    shown = shown(),
                    today = today(),
                )
            // Cards don't show topics, and without them the hand fits a cache row.
            hand.takeIf { it.isNotEmpty() }?.let { dealt -> FeedHandDto(today(), dealt.map { it.repo.copy(topics = null) }) }
        }

    private suspend fun candidates(platform: DiscoveryPlatform): List<FeedCandidate> {
        val key = "feed:candidates:${platform.name}"
        val response =
            cacheManager.get<BackendFeedCandidatesResponse>(key)
                ?: fetchCandidates(platform)
                    .onSuccess { if (it.items.isNotEmpty()) cacheManager.put(key, it, CacheManager.FEED) }
                    .onFailure {
                        logger.error("Feed candidates failed to load", it)
                        if (it.isTimeout()) cacheManager.put(SLOW_KEY, true, SLOW_TTL)
                    }.getOrNull()
        return response?.items.orEmpty().map { it.toDomain(platform) }
    }

    private suspend fun topics(): Map<Long, List<String>> {
        val response =
            cacheManager.get<BackendFeedTopicsResponse>(TOPICS_KEY)
                ?: fetchTopics()
                    .onSuccess { if (it.topics.isNotEmpty()) cacheManager.put(TOPICS_KEY, it, TOPICS_TTL) }
                    .onFailure { logger.error("Feed topics failed to load", it) }
                    .getOrNull()
        return response?.topics.orEmpty()
    }

    // Otherwise every start would wait for the timeout before the shared feed loads.
    private suspend fun isConnectionSlow(): Boolean = cacheManager.get<Boolean>(SLOW_KEY) == true

    private fun Throwable.isTimeout(): Boolean =
        this is HttpRequestTimeoutException || this is ConnectTimeoutException || this is SocketTimeoutException

    private suspend fun shown(): Map<Long, ShownRepo> = cacheManager.get<Map<Long, ShownRepo>>(SHOWN_KEY).orEmpty()

    private fun FeedHandDto.toPage(fromCache: Boolean) =
        FeedPage(
            items = repos,
            page = 1,
            hasMore = false,
            rotation = day.toString(),
            fromCache = fromCache,
        )

    private fun today(): Long = clock.now().toEpochMilliseconds() / 1.days.inWholeMilliseconds

    private companion object {
        const val SHOWN_KEY = "feed:shown"
        const val TOPICS_KEY = "feed:topics"
        const val SLOW_KEY = "feed:slow"

        // Longer than a day, so a hand is still there when the next one can't be dealt.
        val HAND_TTL = 2.days.inWholeMilliseconds
        val SLOW_TTL = 1.hours.inWholeMilliseconds
        val TOPICS_TTL = 7.days.inWholeMilliseconds
        val SHOWN_TTL = FeedDealer.LONG_REST_DAYS.days.inWholeMilliseconds
    }
}
