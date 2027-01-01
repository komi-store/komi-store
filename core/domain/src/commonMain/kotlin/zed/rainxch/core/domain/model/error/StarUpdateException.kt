package zed.rainxch.core.domain.model.error

class StarUpdateException(
    val statusCode: Int,
) : Exception("Star update failed: HTTP $statusCode")
