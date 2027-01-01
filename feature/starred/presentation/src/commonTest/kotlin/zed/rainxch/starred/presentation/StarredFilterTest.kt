package zed.rainxch.starred.presentation

import kotlinx.collections.immutable.persistentListOf
import zed.rainxch.starred.presentation.model.StarredRepositoryUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class StarredFilterTest {
    private val app =
        StarredRepositoryUi(
            repoId = 1,
            repoName = "qwertyuiop",
            repoOwner = "owner",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = "Kotlin",
            repoUrl = "",
            stargazersCount = 0,
            forksCount = 0,
            openIssuesCount = 0,
            isInstalled = false,
            latestRelease = "1.0",
            latestReleaseUrl = null,
            starredAt = null,
        )
    private val sourceOnly = app.copy(repoId = 2, repoName = "other", latestRelease = null)
    private val state = StarredReposState(starredRepositories = persistentListOf(app, sourceOnly), searchQuery = "qwer")

    @Test
    fun late_results_cannot_replace_fast_edits_or_restore_a_cleared_query() {
        val pending = state.filterInputs().filterRows()
        val typed = state.copy(searchQuery = "qwertyuiop")
        val refreshed = state.copy(searchQuery = "", isSyncing = true)

        assertSame(typed, pending.applyTo(typed))
        assertSame(refreshed, pending.applyTo(refreshed))
        val current = typed.filterInputs().filterRows().applyTo(typed)
        assertEquals(listOf(app), current.filteredRepositories)
    }

    @Test
    fun stale_results_cannot_override_a_changed_repo_list_or_visibility() {
        val pending = state.filterInputs().filterRows()
        val synced = state.copy(starredRepositories = persistentListOf(sourceOnly))
        val toggled = state.copy(showAllStarred = true)

        assertSame(synced, pending.applyTo(synced))
        assertSame(toggled, pending.applyTo(toggled))
    }

    @Test
    fun a_current_filter_preserves_sync_status_and_counts_hidden_results() {
        val query = state.copy(searchQuery = " KOTLIN ")
        val pending = query.filterInputs().filterRows()
        val result = pending.applyTo(query.copy(lastSyncTime = 42L))

        assertEquals(42L, result.lastSyncTime)
        assertEquals(listOf(app), result.filteredRepositories)
        assertEquals(1, result.notInstallableCount)
        val all = result.copy(showAllStarred = true)
        val visible = all.filterInputs().filterRows().applyTo(all)
        assertEquals(listOf(app, sourceOnly), visible.filteredRepositories)
    }

    @Test
    fun repositories_that_are_not_checked_yet_do_not_count_as_repositories_without_an_app() {
        val unchecked = sourceOnly.copy(repoId = 3, isReleaseChecked = false)
        val all = StarredReposState(starredRepositories = persistentListOf(app, sourceOnly, unchecked))

        val result = all.filterInputs().filterRows().applyTo(all)

        assertEquals(1, result.notInstallableCount)
        assertEquals(1, result.notCheckedCount)
    }
}
