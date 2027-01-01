package zed.rainxch.feed.domain.model

import kotlinx.serialization.Serializable

// On how many days the feed showed a repo, and the last of them as a UTC epoch day.
@Serializable
data class ShownRepo(
    val times: Int,
    val lastDay: Long,
)
