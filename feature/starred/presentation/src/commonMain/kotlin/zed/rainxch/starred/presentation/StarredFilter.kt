package zed.rainxch.starred.presentation

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import zed.rainxch.starred.presentation.model.StarredRepositoryUi

internal fun StarredReposState.filterInputs() = StarredFilter(starredRepositories, searchQuery, showAllStarred)

internal data class StarredFilter(
    val repositories: ImmutableList<StarredRepositoryUi>,
    val query: String,
    val showAll: Boolean,
) {
    fun filterRows(): FilteredStars {
        val normalized = query.trim().lowercase()
        val matching =
            if (normalized.isBlank()) {
                repositories
            } else {
                repositories.filter { repository ->
                    repository.repoName.lowercase().contains(normalized) ||
                        repository.repoOwner.lowercase().contains(normalized) ||
                        repository.repoDescription?.lowercase()?.contains(normalized) == true ||
                        repository.primaryLanguage?.lowercase()?.contains(normalized) == true
                }
            }
        val installable = matching.filter { it.latestRelease != null }
        val notCheckedCount = matching.count { it.latestRelease == null && !it.isReleaseChecked }
        return FilteredStars(
            inputs = this,
            rows = (if (showAll) matching else installable).toImmutableList(),
            notInstallableCount = matching.size - installable.size - notCheckedCount,
            notCheckedCount = notCheckedCount,
        )
    }
}

internal class FilteredStars(
    private val inputs: StarredFilter,
    private val rows: ImmutableList<StarredRepositoryUi>,
    private val notInstallableCount: Int,
    private val notCheckedCount: Int,
) {
    fun applyTo(state: StarredReposState): StarredReposState {
        // A delayed filter must never replay older edits or roll back a sync.
        if (state.filterInputs() != inputs) return state
        return state.copy(
            filteredRepositories = rows,
            notInstallableCount = notInstallableCount,
            notCheckedCount = notCheckedCount,
        )
    }
}
