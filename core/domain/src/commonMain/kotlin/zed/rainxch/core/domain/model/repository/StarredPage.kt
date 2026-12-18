package zed.rainxch.core.domain.model.repository

data class StarredPage(
    val page: Int,
    val repositories: List<StarredRepository>,
    val hasMore: Boolean,
)
