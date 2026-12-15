package zed.rainxch.core.domain.network

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

// Captures the immutable target directory chosen when a download is enqueued.
data class DownloadTargetSnapshot(
    val directoryPath: String,
    val isCustomDirectory: Boolean = false,
)

data class DownloadDirectoryStatus(
    val configuredDirectory: String? = null,
    val effectiveDirectory: String? = null,
    val isCustomDirectory: Boolean = false,
    val isInternalFallbackActive: Boolean = false,
    val fallbackReason: String? = null,
)

sealed interface TargetDirectoryStatus {
    data object Ready : TargetDirectoryStatus

    data class Unavailable(
        val reason: String,
    ) : TargetDirectoryStatus
}

// Single source of truth for resolving and validating a download's target directory.
// Reserved for future custom-download-directory support (Issue #881) while locking every
// task to its enqueue-time snapshot so mid-flight setting changes never split partial files.
interface DownloadTargetResolver {
    suspend fun resolveForNewDownload(): DownloadTargetSnapshot

    suspend fun verifyWritable(snapshot: DownloadTargetSnapshot): TargetDirectoryStatus

    // Exposed for the Tweaks UI so an invalid custom directory can be reported instead of
    // being silently replaced without explanation. Default implementations keep existing
    // test/platform fakes source-compatible.
    fun observeDownloadDirectoryStatus(): Flow<DownloadDirectoryStatus> =
        flowOf(DownloadDirectoryStatus())
}
