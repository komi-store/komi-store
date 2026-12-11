package zed.rainxch.core.domain.network

// Captures the immutable target directory chosen when a download is enqueued.
data class DownloadTargetSnapshot(
    val directoryPath: String,
    val isCustomDirectory: Boolean = false,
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
}
