package zed.rainxch.details.presentation

import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.utils.RepoIdCodec

// GitHub's star endpoint only receives owner/name, which can also exist on a different forge.
internal val GithubRepoSummary.supportsGitHubStars: Boolean
    get() = sourceHost == null && !RepoIdCodec.isForeignSource(id)
