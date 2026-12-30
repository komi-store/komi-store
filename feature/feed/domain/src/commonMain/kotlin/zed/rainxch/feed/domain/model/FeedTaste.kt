package zed.rainxch.feed.domain.model

data class FeedTaste(
    val interests: List<FeedInterest>,
    // Repos the person already has, saved, opened or hid. The feed never offers these.
    val knownIds: Set<Long>,
)
