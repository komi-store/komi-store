package zed.rainxch.favourites.presentation.import

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

data class ImportStarsState(
    val phase: Phase = Phase.UsernameInput,
    val isAuthenticated: Boolean = true,
    val usernameQuery: String = "",
    val importedUsername: String? = null,
    val isImporting: Boolean = false,
    val candidates: ImmutableList<ImportCandidateUi> = persistentListOf(),
    val filteredCandidates: ImmutableList<ImportCandidateUi> = persistentListOf(),
    val pendingCount: Int = 0,
    val searchQuery: String = "",
    val errorMessage: String? = null,
    val isBulkAdding: Boolean = false,
    val isAddAllPaused: Boolean = false,
    val bulkAddedCount: Int = 0,
    val currentPage: Int = 1,
    val nextCursor: String? = null,
    val totalCount: Int? = null,
    val rateLimited: Boolean = false,
    val hasMore: Boolean = false,
    val isLoadingMore: Boolean = false,
    val loadMoreErrorMessage: String? = null,
) {
    enum class Phase {
        UsernameInput,
        Results,
    }
}
