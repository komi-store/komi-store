package zed.rainxch.core.domain.repository

import kotlinx.coroutines.flow.Flow
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.repository.SeenRepo

interface SeenReposRepository {
    fun getAllSeenRepoIds(): Flow<Set<Long>>

    fun getAllSeenRepos(): Flow<List<SeenRepo>>

    suspend fun markAsSeen(repo: GithubRepoSummary): String

    suspend fun markAsSeen(
        repoId: Long,
        repoName: String,
        repoOwner: String,
        repoOwnerAvatarUrl: String,
        repoDescription: String?,
        primaryLanguage: String?,
        repoUrl: String,
        stargazersCount: Int? = null,
        platforms: List<DiscoveryPlatform> = emptyList(),
        latestReleaseTag: String? = null,
    ): String

    suspend fun enrichSeenRepo(
        repoId: Long,
        visitKey: String,
        stargazersCount: Int?,
        platforms: List<DiscoveryPlatform>,
        latestReleaseTag: String?,
    ): Boolean

    suspend fun removeFromHistory(repoId: Long)

    suspend fun clearAll()
}
