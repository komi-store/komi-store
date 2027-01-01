package zed.rainxch.core.domain.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import zed.rainxch.core.domain.model.repository.StarredPage
import zed.rainxch.core.domain.model.repository.StarredRepository

@Suppress("TooManyFunctions")
interface StarredRepository {
    fun getAllStarred(): Flow<List<StarredRepository>>

    suspend fun isStarred(repoId: Long): Boolean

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

    // Fetches one page and persists it before returning. Page 1 is enough to emit the base list;
    // later pages are only requested when the caller asks for them.
    suspend fun syncStarredPage(
        page: Int = 1,
        forceRefresh: Boolean = false,
    ): Result<StarredPage> =
        syncStarredRepos(forceRefresh).map {
            StarredPage(
                page = page,
                repositories = getAllStarred().first(),
                hasMore = false,
            )
        }

    suspend fun fetchStarredForUsername(username: String): Result<List<StarredRepository>>

    suspend fun fetchStarredPageForUsername(
        username: String,
        page: Int = 1,
    ): Result<StarredPage> =
        fetchStarredForUsername(username).map {
            StarredPage(
                page = page,
                repositories = it,
                hasMore = false,
            )
        }

    suspend fun fetchStarredPageByCursorForUsername(
        username: String,
        cursor: String? = null,
        page: Int = 1,
    ): Result<StarredPage> = fetchStarredPageForUsername(username = username, page = page)

    fun startBackgroundFullSync() {}

    suspend fun probeHasInstallableRelease(
        owner: String,
        repo: String,
    ): Boolean? = null

    suspend fun getLastSyncTime(): Long?

    suspend fun needsSync(): Boolean
}
