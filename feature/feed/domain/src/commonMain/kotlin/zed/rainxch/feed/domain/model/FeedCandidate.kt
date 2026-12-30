package zed.rainxch.feed.domain.model

import zed.rainxch.core.domain.model.account.github.GithubRepoSummary

// One of the day's apps. The server scores them the same for everyone:
// quality is 0 to 1, rising is growth for its size, fresh fades within days of a release.
data class FeedCandidate(
    val repo: GithubRepoSummary,
    val quality: Double,
    val rising: Double,
    val fresh: Double,
)
