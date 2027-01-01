package zed.rainxch.favourites.presentation.import

import kotlinx.collections.immutable.toImmutableList

internal fun ImportStarsState.hasSameFilterInputs(other: ImportStarsState): Boolean =
    searchQuery == other.searchQuery && candidates == other.candidates

internal fun ImportStarsState.withFilteredCandidates(): ImportStarsState {
    val query = searchQuery.trim().lowercase()
    val filtered =
        if (query.isBlank()) {
            candidates
        } else {
            candidates
                .filter { candidate ->
                    candidate.name.lowercase().contains(query) ||
                        candidate.owner.lowercase().contains(query) ||
                        (candidate.description?.lowercase()?.contains(query) == true)
                }.toImmutableList()
        }
    return copy(
        filteredCandidates = filtered,
        pendingCount = candidates.count { it.hasApp && !it.isAlreadyFavourited },
    )
}

// The filter runs in the background, so a late result must not undo newer typing or a newer list.
internal fun ImportStarsState.applyFilterResult(result: ImportStarsState): ImportStarsState =
    if (hasSameFilterInputs(result)) {
        copy(filteredCandidates = result.filteredCandidates, pendingCount = result.pendingCount)
    } else {
        this
    }
