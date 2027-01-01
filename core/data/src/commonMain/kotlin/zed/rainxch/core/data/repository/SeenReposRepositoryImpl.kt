package zed.rainxch.core.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import zed.rainxch.core.data.local.db.dao.SeenRepoDao
import zed.rainxch.core.data.local.db.entities.SeenRepoEntity
import zed.rainxch.core.data.mappers.RepoPlatformNamesCodec
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.repository.SeenRepo
import zed.rainxch.core.domain.model.repository.SeenRepoSnapshot
import zed.rainxch.core.domain.repository.SeenReposRepository
import kotlin.time.Clock
import kotlin.uuid.Uuid

class SeenReposRepositoryImpl(
    private val seenRepoDao: SeenRepoDao,
) : SeenReposRepository {
    override fun getAllSeenRepoIds(): Flow<Set<Long>> = seenRepoDao.getAllSeenRepoIds().map { it.toSet() }

    override fun getAllSeenRepos(): Flow<List<SeenRepo>> =
        seenRepoDao.getAllSeenRepos().map { entities ->
            entities.map { it.toDomain() }
        }

    override suspend fun markAsSeen(repo: GithubRepoSummary): String = seenRepoDao.insertSeen(repo, SeenRepoSnapshot())

    override suspend fun markAsSeen(
        repo: GithubRepoSummary,
        snapshot: SeenRepoSnapshot,
    ): String = seenRepoDao.insertSeen(repo, snapshot)

    override suspend fun markAsSeen(
        repoId: Long,
        repoName: String,
        repoOwner: String,
        repoOwnerAvatarUrl: String,
        repoDescription: String?,
        primaryLanguage: String?,
        repoUrl: String,
    ): String =
        seenRepoDao.insertSeen(
            SeenRepo(
                repoId = repoId,
                repoName = repoName,
                repoOwner = repoOwner,
                repoOwnerAvatarUrl = repoOwnerAvatarUrl,
                repoDescription = repoDescription,
                primaryLanguage = primaryLanguage,
                repoUrl = repoUrl,
                seenAt = Clock.System.now().toEpochMilliseconds(),
            ),
        )

    override suspend fun markAsSeen(repo: SeenRepo): String = seenRepoDao.insertSeen(repo)

    override suspend fun enrichSeenRepo(
        repoId: Long,
        visitKey: String,
        stargazersCount: Int?,
        platforms: List<DiscoveryPlatform>,
        latestReleaseTag: String?,
    ): Boolean =
        seenRepoDao.enrich(
            repoId = repoId,
            visitKey = visitKey,
            stargazersCount = stargazersCount,
            platformNames = RepoPlatformNamesCodec.encode(platforms),
            latestReleaseTag = latestReleaseTag,
        ) > 0

    override suspend fun removeFromHistory(repoId: Long) {
        seenRepoDao.deleteById(repoId)
    }

    override suspend fun clearAll() {
        seenRepoDao.clearAll()
    }

    private fun SeenRepoEntity.toDomain(): SeenRepo =
        SeenRepo(
            repoId = repoId,
            repoName = repoName,
            repoOwner = repoOwner,
            repoOwnerAvatarUrl = repoOwnerAvatarUrl,
            repoDescription = repoDescription,
            primaryLanguage = primaryLanguage,
            repoUrl = repoUrl,
            seenAt = seenAt,
            stargazersCount = stargazersCount,
            platforms = RepoPlatformNamesCodec.decode(platformNames),
            latestReleaseTag = latestReleaseTag,
        )
}

private suspend fun SeenRepoDao.insertSeen(
    repo: GithubRepoSummary,
    snapshot: SeenRepoSnapshot,
): String {
    val visitKey = newVisitKey()
    insert(
        SeenRepoEntity(
            repoId = repo.id,
            repoName = repo.name,
            repoOwner = repo.owner.login,
            repoOwnerAvatarUrl = repo.owner.avatarUrl,
            repoDescription = repo.description,
            primaryLanguage = repo.language,
            repoUrl = repo.htmlUrl,
            seenAt = Clock.System.now().toEpochMilliseconds(),
            stargazersCount = snapshot.stargazersCount,
            platformNames = RepoPlatformNamesCodec.encode(snapshot.platforms),
            latestReleaseTag = snapshot.latestReleaseTag,
            visitKey = visitKey,
        ),
    )
    return visitKey
}

private suspend fun SeenRepoDao.insertSeen(repo: SeenRepo): String {
    val visitKey = newVisitKey()
    insert(
        SeenRepoEntity(
            repoId = repo.repoId,
            repoName = repo.repoName,
            repoOwner = repo.repoOwner,
            repoOwnerAvatarUrl = repo.repoOwnerAvatarUrl,
            repoDescription = repo.repoDescription,
            primaryLanguage = repo.primaryLanguage,
            repoUrl = repo.repoUrl,
            seenAt = Clock.System.now().toEpochMilliseconds(),
            stargazersCount = repo.stargazersCount,
            platformNames = RepoPlatformNamesCodec.encode(repo.platforms),
            latestReleaseTag = repo.latestReleaseTag,
            visitKey = visitKey,
        ),
    )
    return visitKey
}

private fun newVisitKey(): String = Uuid.random().toString()
