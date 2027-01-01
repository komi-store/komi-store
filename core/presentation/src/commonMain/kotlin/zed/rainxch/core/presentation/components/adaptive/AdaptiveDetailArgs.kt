package zed.rainxch.core.presentation.components.adaptive

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Immutable
@Serializable
data class AdaptiveDetailArgs(
    val repositoryId: Long = -1L,
    val owner: String? = null,
    val repo: String? = null,
    val isComingFromUpdate: Boolean = false,
    val sourceHost: String? = null,
    val packageName: String? = null,
)

private val AdaptiveArgsJson = Json { ignoreUnknownKeys = true }

fun AdaptiveDetailArgs.encodeToRouteKey(): String = AdaptiveArgsJson.encodeToString(AdaptiveDetailArgs.serializer(), this)

fun decodeAdaptiveDetailArgs(raw: String): AdaptiveDetailArgs? =
    runCatching { AdaptiveArgsJson.decodeFromString(AdaptiveDetailArgs.serializer(), raw) }.getOrNull()

fun AdaptiveDetailArgs.matches(other: AdaptiveDetailArgs): Boolean =
    repositoryId == other.repositoryId &&
        owner == other.owner &&
        repo == other.repo &&
        sourceHost == other.sourceHost &&
        packageName == other.packageName
