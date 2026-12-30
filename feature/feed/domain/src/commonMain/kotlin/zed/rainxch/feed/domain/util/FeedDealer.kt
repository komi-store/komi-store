package zed.rainxch.feed.domain.util

import zed.rainxch.feed.domain.model.FeedCandidate
import zed.rainxch.feed.domain.model.FeedInterest
import zed.rainxch.feed.domain.model.FeedMatch
import zed.rainxch.feed.domain.model.ShownRepo
import kotlin.math.pow
import kotlin.random.Random

// Puts the feed together from lanes, so it always mixes apps that fit the person with
// rising, new and unexpected ones. Runs on the device: nothing about the person is sent anywhere.
object FeedDealer {
    fun deal(
        candidates: List<FeedCandidate>,
        interests: List<FeedInterest>,
        shown: Map<Long, ShownRepo>,
        today: Long,
        random: Random = Random.Default,
    ): List<FeedCandidate> {
        val matches = FeedMatcher.match(candidates, interests)
        val rested = candidates.filterNot { shown[it.repo.id].isResting(today) }
        // Someone who refreshes all day runs out of rested apps. Repeats beat an empty screen.
        val pool = if (rested.size < MIN_RESTED) candidates else rested
        val entries =
            pool.map { candidate ->
                val times = shown[candidate.repo.id]?.times ?: 0
                Entry(
                    candidate = candidate,
                    match = matches[candidate.repo.id],
                    weight = REPEAT_PENALTY.pow(times) * random.nextDouble(MIN_LUCK, MAX_LUCK),
                    surprise = random.nextDouble(),
                )
            }
        return Table(entries, if (matches.isEmpty()) NEWCOMER_LANES else PERSONAL_LANES).deal()
    }

    private fun ShownRepo?.isResting(today: Long): Boolean {
        if (this == null) return false
        val rest = if (times >= OFTEN_SHOWN) LONG_REST_DAYS else REST_DAYS
        return today - lastDay < rest
    }

    private enum class Lane { Taste, Rising, Fresh, Gem, Classic, Wild }

    private class Entry(
        val candidate: FeedCandidate,
        match: FeedMatch?,
        private val weight: Double,
        private val surprise: Double,
    ) {
        val id = candidate.repo.id
        val owner =
            candidate.repo.owner.login
                .lowercase()
        private val taste = match?.score ?: 0.0
        private val stars = candidate.repo.stargazersCount

        val interestId = match?.interestId.takeIf { taste > CLOSE_MATCH }
        val general = candidate.quality * weight

        fun score(lane: Lane): Double =
            weight *
                when (lane) {
                    Lane.Taste -> taste * (BASE + candidate.quality)
                    Lane.Rising -> candidate.rising * (BASE + taste)
                    Lane.Fresh -> candidate.fresh * (BASE + taste)
                    Lane.Gem -> if (stars < GEM_MAX_STARS) candidate.quality * (BASE + taste) else 0.0
                    Lane.Classic -> if (stars >= CLASSIC_MIN_STARS) candidate.quality else 0.0
                    Lane.Wild -> candidate.quality * (1 - taste) * surprise
                }
    }

    private class Table(
        entries: List<Entry>,
        private val lanes: List<Lane>,
    ) {
        private val queues =
            lanes.toSet().associateWith { lane ->
                entries.filter { it.score(lane) > 0 }.sortedByDescending { it.score(lane) }
            }
        private val rest = entries.sortedByDescending { it.general }

        private val hand = LinkedHashMap<Long, FeedCandidate>()
        private val recentOwners = ArrayDeque<String>()
        private val perInterest = HashMap<Long, Int>()

        fun deal(): List<FeedCandidate> {
            while (hand.size < HAND_SIZE) {
                val lane = lanes[hand.size % lanes.size]
                val next =
                    queues.getValue(lane).firstOrNull { it.fits(lane) }
                        ?: rest.firstOrNull { it.fits(lane) }
                        ?: rest.firstOrNull { it.id !in hand }
                        ?: break
                place(next)
            }
            return hand.values.toList()
        }

        // Without the last rule one chess app would fill the feed with chess.
        private fun Entry.fits(lane: Lane): Boolean {
            val repeats = interestId?.let { perInterest[it] } ?: 0
            val hasRoom = lane == Lane.Wild || repeats < 2 + hand.size / PLACES_PER_REPEAT
            return id !in hand && owner !in recentOwners && hasRoom
        }

        private fun place(entry: Entry) {
            hand[entry.id] = entry.candidate
            entry.interestId?.let { perInterest[it] = (perInterest[it] ?: 0) + 1 }
            recentOwners.addLast(entry.owner)
            if (recentOwners.size > OWNER_GAP) recentOwners.removeFirst()
        }
    }

    const val HAND_SIZE = 400

    const val LONG_REST_DAYS = 30L

    private const val REST_DAYS = 7L
    private const val OFTEN_SHOWN = 3
    private const val MIN_RESTED = 60
    private const val REPEAT_PENALTY = 0.6
    private const val MIN_LUCK = 0.75
    private const val MAX_LUCK = 1.25
    private const val BASE = 0.4

    // Above it a match counts towards what one own app may pull in. Look-alikes often score
    // only a third of the best match, so a higher bar lets one app fill the feed.
    private const val CLOSE_MATCH = 0.2
    private const val GEM_MAX_STARS = 2_000
    private const val CLASSIC_MIN_STARS = 5_000
    private const val OWNER_GAP = 8
    private const val PLACES_PER_REPEAT = 10

    private val PERSONAL_LANES =
        listOf(
            Lane.Taste,
            Lane.Rising,
            Lane.Taste,
            Lane.Fresh,
            Lane.Taste,
            Lane.Gem,
            Lane.Rising,
            Lane.Taste,
            Lane.Fresh,
            Lane.Wild,
        )

    // Nothing is known about the person yet, so well-known apps stand in for the ones that fit.
    private val NEWCOMER_LANES =
        listOf(
            Lane.Rising,
            Lane.Gem,
            Lane.Fresh,
            Lane.Classic,
            Lane.Rising,
            Lane.Fresh,
            Lane.Gem,
            Lane.Classic,
            Lane.Rising,
            Lane.Wild,
        )
}
