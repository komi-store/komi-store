package zed.rainxch.favourites.presentation.import

import kotlinx.collections.immutable.persistentListOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class ImportStarsFilterTest {
    private val app =
        ImportCandidateUi(
            repoId = 1,
            owner = "owner",
            name = "qwertyuiop",
            ownerAvatarUrl = "",
            description = null,
            primaryLanguage = null,
            repoUrl = "",
            stargazersCount = 0,
            isAlreadyFavourited = false,
            hasApp = true,
            isReleaseChecked = true,
        )
    private val other = app.copy(repoId = 2, name = "other")
    private val state = ImportStarsState(candidates = persistentListOf(app, other), searchQuery = "qwer")

    @Test
    fun a_late_result_cannot_undo_newer_typing_or_a_newer_list() {
        val late = state.withFilteredCandidates()
        val typed = state.copy(searchQuery = "qwertyuiop")
        val cleared = state.copy(searchQuery = "")
        val favourited = state.copy(candidates = persistentListOf(app.copy(isAlreadyFavourited = true), other))

        assertSame(typed, typed.applyFilterResult(late))
        assertSame(cleared, cleared.applyFilterResult(late))
        assertSame(favourited, favourited.applyFilterResult(late))
    }

    @Test
    fun a_current_result_changes_only_the_filtered_list_and_the_count() {
        val adding = state.copy(isBulkAdding = true)

        val result = adding.applyFilterResult(state.withFilteredCandidates())

        assertEquals(adding.copy(filteredCandidates = persistentListOf(app), pendingCount = 2), result)
    }

    @Test
    fun only_stars_with_an_app_wait_to_be_added() {
        val withoutApp = other.copy(hasApp = false)
        val unchecked = other.copy(repoId = 3, hasApp = false, isReleaseChecked = false)
        val all = ImportStarsState(candidates = persistentListOf(app, withoutApp, unchecked))

        val result = all.applyFilterResult(all.withFilteredCandidates())

        assertEquals(listOf(app, withoutApp, unchecked), result.filteredCandidates)
        assertEquals(1, result.pendingCount)
    }
}
