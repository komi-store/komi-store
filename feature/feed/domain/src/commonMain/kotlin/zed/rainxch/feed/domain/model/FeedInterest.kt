package zed.rainxch.feed.domain.model

// An app that says something about the person's taste.
data class FeedInterest(
    val repoId: Long,
    val name: String,
    val description: String?,
    val topics: List<String> = emptyList(),
    val weight: Double = 1.0,
)
