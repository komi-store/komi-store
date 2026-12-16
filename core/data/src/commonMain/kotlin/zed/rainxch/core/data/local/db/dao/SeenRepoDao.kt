package zed.rainxch.core.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import zed.rainxch.core.data.local.db.entities.SeenRepoEntity

@Dao
interface SeenRepoDao {
    @Query("SELECT repoId FROM seen_repos")
    fun getAllSeenRepoIds(): Flow<List<Long>>

    @Query("SELECT * FROM seen_repos ORDER BY seenAt DESC")
    fun getAllSeenRepos(): Flow<List<SeenRepoEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: SeenRepoEntity)

    @Query(
        """
        UPDATE seen_repos
           SET stargazersCount = COALESCE(:stargazersCount, stargazersCount),
               platformNames = COALESCE(:platformNames, platformNames),
               latestReleaseTag = COALESCE(:latestReleaseTag, latestReleaseTag)
         WHERE repoId = :repoId AND visitKey = :visitKey
        """,
    )
    suspend fun enrich(
        repoId: Long,
        visitKey: String,
        stargazersCount: Int?,
        platformNames: String?,
        latestReleaseTag: String?,
    ): Int

    @Query("DELETE FROM seen_repos WHERE repoId = :repoId")
    suspend fun deleteById(repoId: Long)

    @Query("DELETE FROM seen_repos")
    suspend fun clearAll()
}
