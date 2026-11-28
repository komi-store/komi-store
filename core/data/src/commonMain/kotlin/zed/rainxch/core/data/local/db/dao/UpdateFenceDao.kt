package zed.rainxch.core.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import zed.rainxch.core.data.local.db.entities.UpdateFenceEntity

@Dao
internal interface UpdateFenceDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun ensure(fence: UpdateFenceEntity)

    @Query("SELECT revision FROM update_fences WHERE packageName = :packageName")
    suspend fun revisionOf(packageName: String): Long?

    @Query(
        """
        UPDATE update_fences
           SET revision = revision + 1
         WHERE packageName = :packageName
           AND revision = :expectedRevision
        """,
    )
    suspend fun advance(
        packageName: String,
        expectedRevision: Long,
    ): Int

    // An install fact that changes update state invalidates in-flight checks without competing
    // for a revision they did not read.
    @Query("UPDATE update_fences SET revision = revision + 1 WHERE packageName = :packageName")
    suspend fun advanceUnconditionally(packageName: String): Int

    @Query("DELETE FROM update_fences WHERE packageName = :packageName")
    suspend fun delete(packageName: String)
}
