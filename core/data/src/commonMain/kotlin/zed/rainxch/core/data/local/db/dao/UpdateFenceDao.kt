package zed.rainxch.core.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import zed.rainxch.core.data.local.db.entities.UpdateFenceEntity

@Dao
internal interface UpdateFenceDao {
    // Zero for a package that has no fence yet, so reading a revision never creates a row.
    @Query(
        """
        SELECT COALESCE(
            (SELECT revision FROM update_fences WHERE packageName = :packageName),
            0
        )
        """,
    )
    suspend fun revisionOf(packageName: String): Long

    @Query("SELECT revision FROM update_fences WHERE packageName = :packageName")
    suspend fun storedRevision(packageName: String): Long?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun createIfMissing(fence: UpdateFenceEntity): Long

    @Query(
        "UPDATE update_fences SET revision = revision + 1 " +
            "WHERE packageName = :packageName AND revision = :expectedRevision",
    )
    suspend fun raiseIfMatched(
        packageName: String,
        expectedRevision: Long,
    ): Int

    @Query("UPDATE update_fences SET revision = revision + 1 WHERE packageName = :packageName")
    suspend fun raise(packageName: String): Int

    @Query("DELETE FROM update_fences WHERE packageName = :packageName")
    suspend fun delete(packageName: String)

    // One compare-and-set: it creates the fence at revision one for a package that has none and
    // moves an existing one only while it still holds the revision the caller read. A non-zero
    // expectation never creates a row, so a deleted package cannot come back with a fresh fence.
    @Transaction
    suspend fun advance(
        packageName: String,
        expectedRevision: Long,
    ): Boolean =
        if (storedRevision(packageName) == null) {
            expectedRevision == 0L && createIfMissing(UpdateFenceEntity(packageName, revision = 1)) >= 0L
        } else {
            raiseIfMatched(packageName, expectedRevision) > 0
        }

    // An install fact advances whatever revision the fence holds, and creates the missing row.
    @Transaction
    suspend fun advanceForInstall(packageName: String): Boolean =
        if (storedRevision(packageName) == null) {
            createIfMissing(UpdateFenceEntity(packageName, revision = 1)) >= 0L
        } else {
            raise(packageName) > 0
        }
}
