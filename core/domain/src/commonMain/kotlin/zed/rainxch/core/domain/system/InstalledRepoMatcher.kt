package zed.rainxch.core.domain.system

import zed.rainxch.core.domain.model.account.github.GithubRepoSummary

interface InstalledRepoMatcher {
    fun matchReposAsync(repos: List<GithubRepoSummary>)
}
