package zed.rainxch.core.domain.model.repository

data class StarredPage(
    val page: Int,
    val repositories: List<StarredRepository>,
    val hasMore: Boolean,
    val nextCursor: String? = null,
    val totalCount: Int? = null,
    val scannedCount: Int = repositories.size,
    val uncheckedCount: Int = 0,
    val rateLimited: Boolean = false,
)
