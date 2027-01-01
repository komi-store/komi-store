package zed.rainxch.core.data.local.db.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import zed.rainxch.core.data.local.db.entities.StarredRepositoryEntity

@Dao
interface StarredRepoDao {
    @Query("SELECT * FROM starred_repos ORDER BY COALESCE(starredAt, addedAt) DESC")
    fun getAllStarred(): Flow<List<StarredRepositoryEntity>>

    @Query("SELECT * FROM starred_repos WHERE repoId = :repoId")
    suspend fun getStarredById(repoId: Long): StarredRepositoryEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM starred_repos WHERE repoId = :repoId)")
    suspend fun isStarred(repoId: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM starred_repos WHERE repoId = :repoId)")
    fun isStarredFlow(repoId: Long): Flow<Boolean>

    @Query("SELECT EXISTS(SELECT 1 FROM starred_repos WHERE repoId = :repoId)")
    suspend fun isStarredSync(repoId: Long): Boolean

    @Upsert
    suspend fun insertStarred(repo: StarredRepositoryEntity)

    @Upsert
    suspend fun insertAllStarred(repos: List<StarredRepositoryEntity>)

    @Query("DELETE FROM starred_repos WHERE repoId = :repoId")
    suspend fun deleteStarredById(repoId: Long)

    @Query("DELETE FROM starred_repos WHERE repoId IN (:repoIds)")
    suspend fun deleteStarredByIds(repoIds: List<Long>)

    @Query("DELETE FROM starred_repos")
    suspend fun clearAll()

    @Query(
        """
        UPDATE starred_repos
        SET isInstalled = :installed,
            installedPackageName = :packageName
        WHERE repoId = :repoId
    """,
    )
    suspend fun updateInstallStatus(
        repoId: Long,
        installed: Boolean,
        packageName: String?,
    )

    @Query(
        """
        UPDATE starred_repos
        SET latestVersion = :version,
            latestReleaseUrl = :releaseUrl,
            lastSyncedAt = :timestamp
        WHERE repoId = :repoId
    """,
    )
    suspend fun updateLatestVersion(
        repoId: Long,
        version: String?,
        releaseUrl: String?,
        timestamp: Long,
    )

    @Query("UPDATE starred_repos SET latestReleaseUrl = '' WHERE repoId = :repoId AND latestVersion IS NULL")
    suspend fun markNothingToInstall(repoId: Long)

    @Query("SELECT COUNT(*) FROM starred_repos")
    suspend fun getCount(): Int

    @Query("SELECT MAX(lastSyncedAt) FROM starred_repos")
    suspend fun getLastSyncTime(): Long?

    @Transaction
    suspend fun replaceAllStarred(repos: List<StarredRepositoryEntity>) {
        clearAll()
        insertAllStarred(repos)
    }
}
