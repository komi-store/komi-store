package zed.rainxch.core.data.network

// Neutral HTTP status failure for direct Ktor calls. Kept separate from BackendException so a
// third-party/GitHub status code is never confused with the Komi backend's own error contract.
class HttpStatusException(
    val statusCode: Int,
    description: String = "",
) : Exception("HTTP $statusCode: $description")
