package zed.rainxch.core.data.network

class HttpStatusException(
    val statusCode: Int,
    description: String,
) : Exception("HTTP $statusCode: $description")
