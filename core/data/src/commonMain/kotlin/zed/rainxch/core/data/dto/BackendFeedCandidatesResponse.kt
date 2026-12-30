package zed.rainxch.core.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class BackendFeedCandidatesResponse(
    val items: List<BackendFeedCandidate> = emptyList(),
)
