package zed.rainxch.core.domain.repository

import kotlinx.coroutines.flow.Flow
import zed.rainxch.core.domain.model.repository.StarredRepository

interface StarredRepository {
    fun getAllStarred(): Flow<List<StarredRepository>>

    suspend fun isStarred(repoId: Long): Boolean

    /**
     * Asks GitHub whether the signed-in user stars [owner]/[repo].
     * Returns null when the state cannot be determined (signed out, offline, error),
     * so callers can keep their local answer instead of guessing "not starred".
     */
    suspend fun verifyStarred(
        owner: String,
        repo: String,
    ): Boolean?

    suspend fun setStarred(
        owner: String,
        repo: String,
        starred: Boolean,
    ): Result<Unit>

    suspend fun syncStarredRepos(forceRefresh: Boolean = false): Result<Unit>

    suspend fun fetchStarredForUsername(username: String): Result<List<StarredRepository>>

    suspend fun getLastSyncTime(): Long?

    suspend fun needsSync(): Boolean
}
