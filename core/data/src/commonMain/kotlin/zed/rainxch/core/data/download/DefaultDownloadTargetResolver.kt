package zed.rainxch.core.data.download

import zed.rainxch.core.domain.network.DownloadTargetResolver
import zed.rainxch.core.domain.network.DownloadTargetSnapshot
import zed.rainxch.core.domain.network.TargetDirectoryStatus
import java.io.File

// Resolves download targets from an optional user-selected directory or the platform default,
// probing writability without silently falling back to another volume on unavailability.
class DefaultDownloadTargetResolver(
    private val defaultDirProvider: () -> String,
    private val customDirProvider: () -> String? = { null },
    private val directoryProbe: (File) -> TargetDirectoryStatus = ::defaultDirectoryProbe,
) : DownloadTargetResolver {
    override suspend fun resolveForNewDownload(): DownloadTargetSnapshot {
        val custom = customDirProvider()?.trim()?.takeIf { it.isNotEmpty() }
        return if (custom != null) {
            DownloadTargetSnapshot(directoryPath = custom, isCustomDirectory = true)
        } else {
            DownloadTargetSnapshot(directoryPath = defaultDirProvider(), isCustomDirectory = false)
        }
    }

    override suspend fun verifyWritable(snapshot: DownloadTargetSnapshot): TargetDirectoryStatus {
        val path = snapshot.directoryPath.trim()
        if (path.isEmpty()) {
            return TargetDirectoryStatus.Unavailable("Empty target directory path")
        }
        return directoryProbe(File(path))
    }

    companion object {
        @Suppress("ReturnCount", "TooGenericExceptionCaught")
        fun defaultDirectoryProbe(dir: File): TargetDirectoryStatus {
            return try {
                if (dir.exists()) {
                    if (!dir.isDirectory) {
                        return TargetDirectoryStatus.Unavailable("Target path is not a directory: ${dir.absolutePath}")
                    }
                } else {
                    if (!dir.mkdirs() && !dir.exists()) {
                        return TargetDirectoryStatus.Unavailable(
                            "Target directory could not be created: ${dir.absolutePath}",
                        )
                    }
                }
                if (!dir.canWrite()) {
                    return TargetDirectoryStatus.Unavailable("Target directory is not writable: ${dir.absolutePath}")
                }
                TargetDirectoryStatus.Ready
            } catch (e: Exception) {
                TargetDirectoryStatus.Unavailable(e.message ?: "Target directory probe failed")
            }
        }
    }
}
