package zed.rainxch.feed.domain.model

// How well a candidate fits, 0 to 1, and the interest it fits best.
data class FeedMatch(
    val score: Double,
    val interestId: Long,
)
