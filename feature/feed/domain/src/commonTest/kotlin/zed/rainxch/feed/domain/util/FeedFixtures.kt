package zed.rainxch.feed.domain.util

import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.feed.domain.model.FeedCandidate

internal fun candidate(
    id: Long,
    name: String = "app$id",
    description: String? = null,
    topics: List<String> = emptyList(),
    owner: String = "owner$id",
    stars: Int = 1_000,
    quality: Double = 0.5,
    rising: Double = 0.0,
    fresh: Double = 0.1,
) = FeedCandidate(
    repo =
        GithubRepoSummary(
            id = id,
            name = name,
            fullName = "$owner/$name",
            owner = GithubUser(id = 0, login = owner, avatarUrl = "", htmlUrl = ""),
            description = description,
            defaultBranch = "main",
            htmlUrl = "",
            stargazersCount = stars,
            forksCount = 0,
            language = null,
            topics = topics,
            releasesUrl = "",
            updatedAt = "",
        ),
    quality = quality,
    rising = rising,
    fresh = fresh,
)

// Apps with nothing in common with anything, so words can be rare or frequent.
internal fun filler(count: Int): List<FeedCandidate> =
    (1L..count).map { candidate(id = 10_000 + it, description = "unrelated$it", topics = listOf("theme$it")) }
