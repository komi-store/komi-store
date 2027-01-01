package zed.rainxch.apps.presentation.starred

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

data class StarredPickerState(
    val phase: Phase = Phase.LoadingStars,
    val totalStarred: Int = 0,
    val candidates: ImmutableList<StarredCandidateUi> = persistentListOf(),
    val scanProgress: Int = 0,
    val scanTotal: Int = 0,
    val showWithoutApk: Boolean = false,
    val searchQuery: String = "",
    val sortRule: StarredPickerSortRule = StarredPickerSortRule.RecentlyStarred,
    val isAuthenticated: Boolean = true,
    val errorMessage: String? = null,
    val rateLimited: Boolean = false,
    val apkCount: Int = 0,
    val notCheckedCount: Int = 0,
    val trackedCount: Int = 0,
    val visibleCandidates: ImmutableList<StarredCandidateUi> = persistentListOf(),
    val currentPage: Int = 1,
    val hasMore: Boolean = false,
    val isLoadingMore: Boolean = false,
    val loadMoreErrorMessage: String? = null,
) {
    val scanFraction: Float
        get() = if (scanTotal > 0) scanProgress.toFloat() / scanTotal else 0f

    enum class Phase {
        LoadingStars,
        ScanningReleases,
        Ready,
        Empty,
    }
}
