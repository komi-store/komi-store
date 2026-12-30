package zed.rainxch.core.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class BackendFeedTopicsResponse(
    val topics: Map<Long, List<String>> = emptyMap(),
)
