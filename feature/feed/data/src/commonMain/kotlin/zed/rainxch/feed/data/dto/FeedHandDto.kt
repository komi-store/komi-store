package zed.rainxch.feed.data.dto

import kotlinx.serialization.Serializable
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary

@Serializable
data class FeedHandDto(
    val day: Long,
    val repos: List<GithubRepoSummary>,
)
