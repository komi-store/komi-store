package zed.rainxch.favourites.presentation

import kotlinx.collections.immutable.toImmutableList

internal fun FavouritesState.hasSameFilterInputs(other: FavouritesState): Boolean =
    searchQuery == other.searchQuery && favouriteRepositories == other.favouriteRepositories

internal fun FavouritesState.withFilteredRepositories(): FavouritesState {
    val query = searchQuery.trim().lowercase()
    val filtered =
        if (query.isBlank()) {
            favouriteRepositories
        } else {
            favouriteRepositories
                .filter { repo ->
                    repo.repoName.lowercase().contains(query) ||
                        repo.repoOwner.lowercase().contains(query) ||
                        (repo.repoDescription?.lowercase()?.contains(query) == true) ||
                        (repo.primaryLanguage?.lowercase()?.contains(query) == true)
                }.toImmutableList()
        }
    return copy(filteredRepositories = filtered)
}

// The filter runs in the background, so a late result must not undo newer typing or a newer list.
internal fun FavouritesState.applyFilterResult(result: FavouritesState): FavouritesState =
    if (hasSameFilterInputs(result)) copy(filteredRepositories = result.filteredRepositories) else this
