package zed.rainxch.core.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class BackendFeedCandidate(
    val repo: BackendRepoResponse,
    val quality: Double = 0.0,
    val rising: Double = 0.0,
    val fresh: Double = 0.0,
)
