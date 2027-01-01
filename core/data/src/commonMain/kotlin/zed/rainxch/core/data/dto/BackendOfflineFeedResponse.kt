package zed.rainxch.core.data.dto

import kotlinx.serialization.Serializable

// No default for `repositories`: a file without them has to fail, not pass as an empty feed.
@Serializable
data class BackendOfflineFeedResponse(
    val repositories: List<BackendRepoResponse>,
    val rotation: String = "",
)
