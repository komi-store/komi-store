package zed.rainxch.core.data.download

import zed.rainxch.core.data.local.DesktopAppDataPaths
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import java.io.File
import java.nio.file.Files

data class FileStoreInfo(
    val storeId: Any,
    val usableBytes: Long,
)

interface FileStoreSpaceProbe {
    fun probe(dir: File): FileStoreInfo
}

object DefaultFileStoreSpaceProbe : FileStoreSpaceProbe {
    override fun probe(dir: File): FileStoreInfo {
        val anchor = resolveExistingAnchor(dir)
        val store = Files.getFileStore(anchor.toPath())
        return FileStoreInfo(storeId = store, usableBytes = store.usableSpace)
    }

    private fun resolveExistingAnchor(dir: File): File {
        var current: File? = dir
        while (current != null && !current.exists()) {
            current = current.parentFile
        }
        return current ?: dir
    }
}

// Desktop (Windows/macOS/Linux) space preflight with zero-write reservation avoidance.
// Uses Files.getFileStore to distinguish same-volume (remaining + 50MB) vs cross-volume
// (target remaining + 10MB and DB volume >= 20MB).
class DesktopDownloadStoragePreflight(
    private val dbDirProvider: () -> File = { DesktopAppDataPaths.appDataDir() },
    private val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
    private val fileStoreProbe: FileStoreSpaceProbe = DefaultFileStoreSpaceProbe,
) : DownloadStoragePreflight {
    override suspend fun ensureSpaceForDownload(
        targetDir: File,
        expectedTotalBytes: Long,
        reusablePartBytes: Long,
        downloadId: String,
    ) {
        val remaining = remainingDownloadBytes(expectedTotalBytes, reusablePartBytes)
        if (remaining <= 0L) return

        val targetInfo = fileStoreProbe.probe(targetDir)
        val dbDir = dbDirProvider()
        val dbInfo = fileStoreProbe.probe(dbDir)

        if (targetInfo.storeId == dbInfo.storeId) {
            val required = remaining + SAME_STORE_BUFFER_BYTES
            if (targetInfo.usableBytes < required) {
                reportAndFail(
                    downloadId = downloadId,
                    targetDir = targetDir,
                    remainingBytes = remaining,
                    requiredBytes = required,
                    availableBytes = targetInfo.usableBytes,
                    mode = "desktop_same_store",
                )
            }
        } else {
            val targetRequired = remaining + CROSS_STORE_TARGET_BUFFER_BYTES
            if (targetInfo.usableBytes < targetRequired) {
                reportAndFail(
                    downloadId = downloadId,
                    targetDir = targetDir,
                    remainingBytes = remaining,
                    requiredBytes = targetRequired,
                    availableBytes = targetInfo.usableBytes,
                    mode = "desktop_cross_store_target",
                )
            }
            if (dbInfo.usableBytes < CROSS_STORE_DB_BUFFER_BYTES) {
                reportAndFail(
                    downloadId = downloadId,
                    targetDir = dbDir,
                    remainingBytes = remaining,
                    requiredBytes = CROSS_STORE_DB_BUFFER_BYTES,
                    availableBytes = dbInfo.usableBytes,
                    mode = "desktop_cross_store_db",
                )
            }
        }
    }

    @Suppress("LongParameterList")
    private fun reportAndFail(
        downloadId: String,
        targetDir: File,
        remainingBytes: Long,
        requiredBytes: Long,
        availableBytes: Long,
        mode: String,
    ): Nothing {
        reporter.report(
            SchedulingFallbackEvent(
                fallbackKind = StorageManagerDownloadPreflight.FALLBACK_INSUFFICIENT_STORAGE,
                severity = DiagnosticSeverity.WARN,
                outcome = "failed",
                detailCode = FailureCode.InsufficientStorage.wireName,
                operationId = "dl:$downloadId",
                stage = "download-storage-preflight",
                extraData =
                    mapOf(
                        "targetDir" to targetDir.absolutePath,
                        "remainingBytes" to remainingBytes.toString(),
                        "requiredBytes" to requiredBytes.toString(),
                        "availableBytes" to availableBytes.toString(),
                        "mode" to mode,
                    ),
            ),
        )
        throw DownloadFailureException(
            failureCode = FailureCode.InsufficientStorage,
            message =
                "Insufficient storage ($mode) in ${targetDir.absolutePath}: " +
                    "need $requiredBytes bytes, available $availableBytes bytes",
        )
    }

    companion object {
        const val SAME_STORE_BUFFER_BYTES = 50L * 1024L * 1024L
        const val CROSS_STORE_TARGET_BUFFER_BYTES = 10L * 1024L * 1024L
        const val CROSS_STORE_DB_BUFFER_BYTES = 20L * 1024L * 1024L
    }
}
