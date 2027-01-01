package zed.rainxch.home.presentation.categorylist

sealed interface CategoryListEvent {
    data class NavigateToDetails(
        val repoId: Long,
        val owner: String,
        val repo: String,
    ) : CategoryListEvent
}
