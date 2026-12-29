package zed.rainxch.feed.data.source

import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.dto.BackendFeedCandidate
import zed.rainxch.core.data.dto.BackendFeedCandidatesResponse
import zed.rainxch.core.data.dto.BackendFeedTopicsResponse
import zed.rainxch.core.data.dto.BackendRepoOwner
import zed.rainxch.core.data.dto.BackendRepoResponse
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.feed.domain.model.FeedInterest
import zed.rainxch.feed.domain.model.FeedPage
import zed.rainxch.feed.domain.model.FeedTaste
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

class PersonalFeedSourceTest {
    private var now = Clock.System.now()
    private var isServerUp = true
    private var isTooSlow = false
    private var candidateIds = 1L..900L
    private var topics = emptyMap<Long, List<String>>()
    private var taste = FeedTaste(interests = emptyList(), knownIds = emptySet())
    private var topicRequests = 0
    private var candidateRequests = 0

    private val cache = CacheManager(FakeCacheDao())

    private fun source() =
        PersonalFeedSource(
            fetchCandidates = {
                candidateRequests++
                answer { BackendFeedCandidatesResponse(candidateIds.map(::candidate)) }
            },
            fetchTopics = {
                topicRequests++
                answer { BackendFeedTopicsResponse(topics) }
            },
            loadTaste = { taste },
            cacheManager = cache,
            logger = NoOpLogger,
            clock =
                object : Clock {
                    override fun now(): Instant = now
                },
        )

    private fun <T> answer(response: () -> T): Result<T> =
        when {
            isTooSlow -> Result.failure(HttpRequestTimeoutException("feed", 10_000))
            isServerUp -> Result.success(response())
            else -> Result.failure(IOException("offline"))
        }

    private fun candidate(id: Long) =
        BackendFeedCandidate(
            repo =
                BackendRepoResponse(
                    id = id,
                    name = "app$id",
                    fullName = "owner$id/app$id",
                    owner = BackendRepoOwner(login = "owner$id"),
                    description = "unrelated$id",
                    htmlUrl = "https://github.com/owner$id/app$id",
                    stargazersCount = 1_000,
                    forksCount = 0,
                    topics = if (id <= CHESS_APPS) listOf("chess") else emptyList(),
                ),
            quality = 0.5,
            fresh = 0.1,
        )

    private suspend fun PersonalFeedSource.load(
        page: Int = 1,
        forceRefresh: Boolean = false,
    ): FeedPage? = page(DiscoveryPlatform.Android, page, forceRefresh)

    private fun FeedPage?.ids(): List<Long> = assertNotNull(this).items.map { it.id }

    @Test
    fun pages_read_on_in_the_hand_of_the_day() =
        runBlocking {
            val source = source()

            val pages = (1..20).map { source.load(page = it) }

            val ids = pages.flatMap { it.ids() }
            assertEquals(400, ids.toSet().size)
            assertTrue(pages.dropLast(1).all { assertNotNull(it).hasMore })
            assertEquals(false, pages.last()?.hasMore)
            assertEquals(ids.take(20), source().load().ids())
        }

    @Test
    fun a_new_day_and_a_refresh_deal_apps_that_were_not_shown_yet() =
        runBlocking {
            val source = source()
            val first = source.load().ids()
            source.markShown(first)

            val refreshed = source.load(forceRefresh = true).ids()
            source.markShown(refreshed)
            now += 1.days
            val tomorrow = source.load().ids()

            assertEquals(60, (first + refreshed + tomorrow).toSet().size)
        }

    @Test
    fun showing_an_app_twice_a_day_counts_once() =
        runBlocking {
            candidateIds = 1L..100L
            val source = source()

            repeat(3) { source.markShown(listOf(1)) }
            now += 8.days

            assertTrue(1L in (1..5).flatMap { source.load(page = it).ids() })
        }

    @Test
    fun the_last_hand_stays_when_the_next_one_cannot_be_dealt() =
        runBlocking {
            val source = source()
            val yesterday = source.load().ids()

            isServerUp = false
            cache.invalidate("feed:candidates:Android")
            now += 1.days

            assertEquals(yesterday, source.load().ids())
        }

    @Test
    fun there_is_no_page_without_a_hand() =
        runBlocking {
            assertNull(source().load(page = 2))

            isServerUp = false
            assertNull(source().load())
        }

    @Test
    fun a_slow_connection_waits_for_the_download_only_once() =
        runBlocking {
            isTooSlow = true
            repeat(3) { assertNull(source().load()) }
            assertEquals(1, candidateRequests)

            isTooSlow = false
            assertNotNull(source().load(forceRefresh = true))
            assertEquals(2, candidateRequests)
        }

    @Test
    fun an_offline_start_tries_again_on_the_next_load() =
        runBlocking<Unit> {
            isServerUp = false
            assertNull(source().load())

            isServerUp = true
            assertNotNull(source().load())
        }

    @Test
    fun known_apps_are_left_out_and_their_topics_steer_the_hand() =
        runBlocking {
            taste =
                FeedTaste(
                    interests = listOf(FeedInterest(repoId = OWN_APP, name = "own", description = null)),
                    knownIds = setOf(OWN_APP, 2, 3),
                )
            topics = mapOf(OWN_APP to listOf("chess"))
            val source = source()

            val hand = (1..20).flatMap { source.load(page = it).ids() }
            source.load(forceRefresh = true)

            assertTrue(hand.first() in 1L..CHESS_APPS)
            assertTrue(hand.none { it in taste.knownIds })
            assertEquals(1, topicRequests)
        }

    @Test
    fun topics_are_not_requested_for_someone_without_apps() =
        runBlocking {
            source().load()

            assertEquals(0, topicRequests)
        }

    private object NoOpLogger : KomiStoreLogger {
        override fun debug(message: String) = Unit

        override fun info(message: String) = Unit

        override fun warn(message: String) = Unit

        override fun error(
            message: String,
            throwable: Throwable?,
        ) = Unit
    }

    private companion object {
        const val CHESS_APPS = 40L
        const val OWN_APP = 5_000L
    }
}
