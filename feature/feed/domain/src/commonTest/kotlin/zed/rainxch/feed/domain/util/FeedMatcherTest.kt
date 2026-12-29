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
                candidate(id = 11, topics = listOf("podcast"))
        val opened = podcastPlayer.copy(repoId = 3, weight = 0.5)

        val matches = FeedMatcher.match(candidates, listOf(opened, podcastPlayer))

        assertEquals(podcastPlayer.repoId, matches.getValue(11).interestId)
    }

    @Test
    fun one_shared_word_is_far_from_a_real_match() {
        val lookAlikes = (11L..13L).map { candidate(id = it, description = "Listen to a podcast", topics = listOf("podcast", "audio")) }
        val byChance = (101L..140L).map { candidate(id = it, description = "File manager number$it") }

        val matches = FeedMatcher.match(filler(count = 600) + lookAlikes + byChance, listOf(podcastPlayer))

        assertTrue(lookAlikes.all { matches.getValue(it.repo.id).score > 0.9 })
        assertTrue(byChance.all { matches.getValue(it.repo.id).score < 0.2 })
    }

    @Test
    fun nothing_matches_without_interests() {
        assertTrue(FeedMatcher.match(filler(count = 100), interests = emptyList()).isEmpty())
    }
}
