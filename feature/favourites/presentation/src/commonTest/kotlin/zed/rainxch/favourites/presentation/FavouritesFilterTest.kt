package zed.rainxch.favourites.presentation

import kotlinx.collections.immutable.persistentListOf
import zed.rainxch.favourites.presentation.model.FavouriteRepository
import zed.rainxch.favourites.presentation.model.FavouritesSortRule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class FavouritesFilterTest {
    private val app =
        FavouriteRepository(
            repoId = 1,
            repoName = "qwertyuiop",
            repoOwner = "owner",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = "Kotlin",
            repoUrl = "",
            addedAtFormatter = "",
            latestRelease = null,
            latestReleaseUrl = null,
        )
    private val other = app.copy(repoId = 2, repoName = "other", primaryLanguage = null)
    private val state = FavouritesState(favouriteRepositories = persistentListOf(app, other), searchQuery = "qwer")

    @Test
    fun a_late_result_cannot_undo_newer_typing_or_a_newer_list() {
        val late = state.withFilteredRepositories()
        val typed = state.copy(searchQuery = "qwertyuiop")
        val cleared = state.copy(searchQuery = "")
        val removed = state.copy(favouriteRepositories = persistentListOf(other))

        assertSame(typed, typed.applyFilterResult(late))
        assertSame(cleared, cleared.applyFilterResult(late))
        assertSame(removed, removed.applyFilterResult(late))
    }

    @Test
    fun a_current_result_only_changes_the_filtered_list() {
        val query = state.copy(searchQuery = " KOTLIN ")
        val sorted = query.copy(sortRule = FavouritesSortRule.NameAsc)

        val result = sorted.applyFilterResult(query.withFilteredRepositories())

        assertEquals(sorted.copy(filteredRepositories = persistentListOf(app)), result)
    }
}
