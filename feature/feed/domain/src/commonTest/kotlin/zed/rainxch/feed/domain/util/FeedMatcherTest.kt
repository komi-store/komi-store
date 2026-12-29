package zed.rainxch.feed.domain.util

import zed.rainxch.feed.domain.model.FeedInterest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FeedMatcherTest {
    private val podcastPlayer =
        FeedInterest(repoId = 1, name = "AntennaPod", description = "A podcast manager", topics = listOf("podcast", "audio"))
    private val passwords =
        FeedInterest(repoId = 2, name = "KeePassDX", description = "Password safe", topics = listOf("password-manager"))

    @Test
    fun an_app_fits_the_interest_it_shares_the_most_with() {
        val candidates =
            filler(count = 100) +
                candidate(id = 11, description = "Listen to every podcast", topics = listOf("podcast", "audio")) +
                candidate(id = 12, description = "Password vault", topics = listOf("password-manager"))

        val matches = FeedMatcher.match(candidates, listOf(podcastPlayer, passwords))

        assertEquals(setOf(11L, 12L), matches.keys)
        assertEquals(podcastPlayer.repoId, matches.getValue(11).interestId)
        assertEquals(passwords.repoId, matches.getValue(12).interestId)
    }

    @Test
    fun the_topics_of_an_interest_find_apps_its_text_does_not() {
        val candidates = filler(count = 100) + candidate(id = 11, topics = listOf("audio"))
        val withoutTopics = podcastPlayer.copy(topics = emptyList())

        assertTrue(FeedMatcher.match(candidates, listOf(withoutTopics)).isEmpty())
        assertEquals(setOf(11L), FeedMatcher.match(candidates, listOf(podcastPlayer)).keys)
    }

    @Test
    fun words_that_many_apps_use_match_nothing() {
        val candidates = (1L..100L).map { candidate(id = it, description = "A podcast player for android, unrelated$it") }

        assertTrue(FeedMatcher.match(candidates, listOf(podcastPlayer)).isEmpty())
    }

    @Test
    fun an_opened_app_counts_less_than_an_installed_one() {
        val candidates =
            filler(count = 100) +
                candidate(id = 11, topics = listOf("podcast")) +
                candidate(id = 12, topics = listOf("password-manager"))

        val matches = FeedMatcher.match(candidates, listOf(podcastPlayer, passwords.copy(topics = listOf("podcast"), weight = 0.5)))

        assertEquals(podcastPlayer.repoId, matches.getValue(11).interestId)
        assertTrue(matches.values.all { it.score in 0.0..1.0 })
    }

    @Test
    fun nothing_matches_without_interests() {
        assertTrue(FeedMatcher.match(filler(count = 100), interests = emptyList()).isEmpty())
    }
}
