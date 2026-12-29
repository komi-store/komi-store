package zed.rainxch.feed.domain.util

import zed.rainxch.feed.domain.model.FeedCandidate
import zed.rainxch.feed.domain.model.FeedInterest
import zed.rainxch.feed.domain.model.ShownRepo
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FeedDealerTest {
    private val chess = FeedInterest(repoId = 1, name = "chess", description = null, topics = listOf("chess"))
    private val music = FeedInterest(repoId = 2, name = "music", description = null, topics = listOf("music"))

    private fun deal(
        candidates: List<FeedCandidate>,
        interests: List<FeedInterest> = emptyList(),
        shown: Map<Long, ShownRepo> = emptyMap(),
        seed: Int = 1,
    ): List<Long> = FeedDealer.deal(candidates, interests, shown, TODAY, Random(seed)).map { it.repo.id }

    @Test
    fun apps_that_fit_lead_the_feed_but_never_fill_it() {
        val chessApps = (1L..60L).map { candidate(id = it, topics = listOf("chess")) }

        val firstPage = deal(filler(count = 900) + chessApps, listOf(chess)).take(20)

        assertTrue(firstPage.first() in 1L..60L)
        assertTrue(firstPage.count { it in 1L..60L } in 2..5, "$firstPage")
    }

    @Test
    fun every_interest_gets_its_turn() {
        val chessApps = (1L..40L).map { candidate(id = it, topics = listOf("chess"), quality = 0.9) }
        val musicApps = (101L..140L).map { candidate(id = it, topics = listOf("music"), quality = 0.3) }

        val firstPage = deal(filler(count = 900) + chessApps + musicApps, listOf(chess, music)).take(20)

        assertTrue(firstPage.any { it in 1L..40L } && firstPage.any { it in 101L..140L }, "$firstPage")
    }

    @Test
    fun loose_matches_of_one_app_do_not_fill_the_feed() {
        val chessApps = (1L..3L).map { candidate(id = it, topics = listOf("chess")) }
        val looseMusicApps = (101L..120L).map { candidate(id = it, description = "Music one$it two$it three$it four$it") }

        val firstPage = deal(filler(count = 900) + chessApps + looseMusicApps, listOf(chess, music)).take(20)

        assertTrue(firstPage.count { it in 101L..120L } in 1..3, "$firstPage")
    }

    @Test
    fun rising_and_fresh_apps_show_up_for_everyone() {
        val rising = (1L..5L).map { candidate(id = it, rising = 0.9, fresh = 0.0, quality = 0.1) }
        val fresh = (11L..15L).map { candidate(id = it, fresh = 0.9, quality = 0.1) }
        val candidates = filler(count = 300) + rising + fresh + candidate(id = 21, topics = listOf("chess"))

        for (interests in listOf(emptyList(), listOf(chess))) {
            val firstPage = deal(candidates, interests).take(20)
            assertTrue(firstPage.any { it in 1L..5L } && firstPage.any { it in 11L..15L }, "$firstPage")
        }
    }

    @Test
    fun a_shown_app_rests_for_a_week_and_an_often_shown_one_for_a_month() {
        val candidates = filler(count = 100) + (1L..4L).map { candidate(id = it, quality = 1.0) }
        val shown =
            mapOf(
                1L to ShownRepo(times = 1, lastDay = TODAY - 6),
                2L to ShownRepo(times = 1, lastDay = TODAY - 7),
                3L to ShownRepo(times = 3, lastDay = TODAY - 29),
                4L to ShownRepo(times = 3, lastDay = TODAY - 30),
            )

        assertEquals(setOf(2L, 4L), deal(candidates, shown = shown).filter { it in shown }.toSet())
    }

    @Test
    fun repeats_come_back_when_almost_everything_was_shown() {
        val candidates = filler(count = 100)
        val shown = candidates.associate { it.repo.id to ShownRepo(times = 1, lastDay = TODAY) }

        assertEquals(100, deal(candidates, shown = shown).size)
    }

    @Test
    fun an_owner_does_not_repeat_within_eight_places() {
        val sameOwner = (1L..20L).map { candidate(id = it, owner = if (it % 2 == 0L) "Prolific" else "prolific", quality = 1.0) }

        val hand = deal(filler(count = 300) + sameOwner)

        val places = hand.withIndex().filter { it.value in 1L..20L }.map { it.index }
        assertTrue(places.zipWithNext { a, b -> b - a }.all { it > 8 }, "$places")
    }

    @Test
    fun a_hand_has_no_duplicates_and_stops_at_its_size() {
        val hand = deal(filler(count = 900))

        assertEquals(FeedDealer.HAND_SIZE, hand.size)
        assertEquals(hand.size, hand.toSet().size)
        assertTrue(deal(emptyList()).isEmpty())
    }

    @Test
    fun a_refresh_deals_another_hand() {
        val candidates = filler(count = 900)

        val first = deal(candidates, seed = 1).take(20).toSet()
        val second = deal(candidates, seed = 2).take(20).toSet()

        assertTrue((first intersect second).size < 10)
    }

    private companion object {
        const val TODAY = 20_816L
    }
}
