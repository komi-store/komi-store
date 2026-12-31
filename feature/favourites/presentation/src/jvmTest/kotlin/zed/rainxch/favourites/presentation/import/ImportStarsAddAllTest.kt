package zed.rainxch.favourites.presentation.import

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.repository.FavoriteRepo
import zed.rainxch.core.domain.model.repository.StarredPage
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.scheduling.UserRetry
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import zed.rainxch.core.domain.model.repository.StarredRepository as StarredRepoModel

class ImportStarsAddAllTest {
    private val stars = FakeStarredRepository()
    private val favourites = FakeFavouritesRepository()
    private val viewModel =
        ImportStarsViewModel(
            starredRepository = stars,
            favouritesRepository = favourites,
            userSessionRepository = proxy { name -> if (name == "isUserLoggedIn") flowOf(true) else null },
            logger = proxy { null },
        )

    @Test
    fun add_all_keeps_what_is_loaded_at_a_rate_limit_and_goes_on_from_there() =
        runBlocking {
            var limited = true
            val retries = mutableListOf<Boolean>()
            stars.pages = { _, cursor ->
                retries += currentCoroutineContext()[UserRetry] != null
                when {
                    cursor == null -> {
                        Result.success(
                            StarredPage(1, listOf(star(1L), star(2L, hasApp = false)), hasMore = true, nextCursor = "next", totalCount = 4),
                        )
                    }

                    limited -> {
                        Result.failure(RateLimitException(RateLimitInfo(limit = 0, remaining = 0, resetTimestamp = 0L)))
                    }

                    else -> {
                        Result.success(StarredPage(2, listOf(star(3L), star(4L)), hasMore = false, totalCount = 4))
                    }
                }
            }
            importStarsOf("alice")
            assertEquals(
                listOf(true, false),
                viewModel.state.value.candidates
                    .map { it.hasApp },
            )

            viewModel.onAction(ImportStarsAction.OnAddAll)
            val paused = awaitState { it.isAddAllPaused }
            assertTrue(paused.rateLimited)
            assertFalse(paused.isBulkAdding)
            assertEquals(1, paused.bulkAddedCount)
            assertEquals(setOf(1L), favourites.ids())

            limited = false
            // The paused run may still be finishing, and a tap does nothing until it has.
            withTimeout(TIMEOUT_MS) {
                while (viewModel.state.value.isAddAllPaused) {
                    viewModel.onAction(ImportStarsAction.OnAddAll)
                    delay(10L)
                }
            }
            val done = awaitState { !it.isBulkAdding && !it.hasMore }
            assertFalse(done.isAddAllPaused)
            assertFalse(done.rateLimited)
            assertEquals(3, done.bulkAddedCount)
            assertEquals(setOf(1L, 3L, 4L), favourites.ids())
            assertEquals(listOf(false, false, true), retries)
        }

    @Test
    fun try_another_stops_add_all_and_keeps_the_old_stars_out_of_the_new_list() =
        runBlocking {
            val requested = CompletableDeferred<Unit>()
            val latePage = CompletableDeferred<Unit>()
            stars.pages = { username, cursor ->
                when {
                    username == "bob" -> {
                        Result.success(StarredPage(1, listOf(star(9L)), hasMore = false))
                    }

                    cursor == null -> {
                        Result.success(StarredPage(1, listOf(star(1L)), hasMore = true, nextCursor = "next"))
                    }

                    else -> {
                        requested.complete(Unit)
                        latePage.await()
                        Result.success(StarredPage(2, listOf(star(2L)), hasMore = false))
                    }
                }
            }
            importStarsOf("alice")
            viewModel.onAction(ImportStarsAction.OnAddAll)
            withTimeout(TIMEOUT_MS) { requested.await() }

            viewModel.onAction(ImportStarsAction.OnResetImport)
            assertFalse(viewModel.state.value.isBulkAdding)
            latePage.complete(Unit)
            importStarsOf("bob")

            assertEquals(
                listOf(9L),
                viewModel.state.value.candidates
                    .map { it.repoId },
            )
            assertFalse(viewModel.state.value.isBulkAdding)
            assertEquals(setOf(1L), favourites.ids())
        }

    private suspend fun importStarsOf(username: String) {
        viewModel.onAction(ImportStarsAction.OnUsernameQueryChange(username))
        viewModel.onAction(ImportStarsAction.OnImportClick)
        val _ = awaitState { it.importedUsername == username }
    }

    private suspend fun awaitState(predicate: (ImportStarsState) -> Boolean): ImportStarsState =
        withTimeout(TIMEOUT_MS) { viewModel.state.first(predicate) }

    private fun star(
        id: Long,
        hasApp: Boolean = true,
    ) = StarredRepoModel(
        repoId = id,
        repoName = "repo$id",
        repoOwner = "acme",
        repoOwnerAvatarUrl = "",
        repoDescription = null,
        primaryLanguage = null,
        repoUrl = "https://github.com/acme/repo$id",
        stargazersCount = 0,
        forksCount = 0,
        openIssuesCount = 0,
        latestVersion = if (hasApp) "v1" else null,
        latestReleaseUrl = null,
        starredAt = null,
        addedAt = 0L,
        lastSyncedAt = 0L,
        isReleaseChecked = true,
    )

    private class FakeFavouritesRepository : FavouritesRepository {
        private val rows = MutableStateFlow(emptyList<FavoriteRepo>())

        fun ids(): Set<Long> = rows.value.map { it.repoId }.toSet()

        override fun getAllFavorites(): Flow<List<FavoriteRepo>> = rows

        override fun isFavorite(repoId: Long): Flow<Boolean> = rows.map { list -> list.any { it.repoId == repoId } }

        override suspend fun isFavoriteSync(repoId: Long): Boolean = repoId in ids()

        override suspend fun addFavorite(repo: FavoriteRepo) {
            rows.update { it + repo }
        }

        override suspend fun toggleFavorite(repo: FavoriteRepo) = Unit

        override suspend fun updateFavoriteInstallStatus(
            repoId: Long,
            installed: Boolean,
            packageName: String?,
        ) = Unit
    }

    private class FakeStarredRepository : StarredRepository {
        var pages: suspend (username: String, cursor: String?) -> Result<StarredPage> = { _, _ -> error("no pages") }

        override suspend fun fetchStarredPageByCursorForUsername(
            username: String,
            cursor: String?,
            page: Int,
        ): Result<StarredPage> = pages(username, cursor)

        override fun getAllStarred(): Flow<List<StarredRepoModel>> = flowOf(emptyList())

        override suspend fun isStarred(repoId: Long): Boolean = false

        override suspend fun verifyStarred(
            owner: String,
            repo: String,
        ): Boolean? = null

        override suspend fun setStarred(
            owner: String,
            repo: String,
            starred: Boolean,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun syncStarredRepos(forceRefresh: Boolean): Result<Unit> = Result.success(Unit)

        override suspend fun fetchStarredForUsername(username: String): Result<List<StarredRepoModel>> = Result.success(emptyList())

        override suspend fun getLastSyncTime(): Long? = null

        override suspend fun needsSync(): Boolean = false
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L

        inline fun <reified T : Any> proxy(crossinline answer: (methodName: String) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> answer(method.name) } as T
    }
}
