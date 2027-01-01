package zed.rainxch.core.data.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import java.io.File
import java.io.IOException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException

// Finalizes a completed .part file into its destination path after streams and gateway leases
// are closed. Retries transient NTFS / antivirus lock collisions with bounded backoff and keeps
// the .part file intact if locks persist so the user does not lose downloaded bytes.
class AtomicFileFinalizer(
    private val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
    private val backoffDelaysMs: List<Long> = DEFAULT_BACKOFF_DELAYS_MS,
    private val delayFn: suspend (Long) -> Unit = { durationMs -> delay(durationMs) },
    private val moveAction: (File, File) -> Unit = DownloadTransferSupport::moveAtomicDefault,
    private val onFinalized: suspend (File) -> Unit = {},
) {
    @Suppress("CyclomaticComplexMethod", "ThrowsCount", "InstanceOfCheckForException")
    suspend fun finalizePart(
        partFile: File,
        destination: File,
        metaFile: File,
        downloadId: String,
    ) {
        var lastLockError: FileSystemException? = null
        val totalAttempts = backoffDelaysMs.size + 1
        for (attempt in 0 until totalAttempts) {
            currentCoroutineContext().ensureActive()
            val targetDir = destination.parentFile ?: partFile.parentFile
            if (
                targetDir == null ||
                !DownloadDirectorySupport.ensureWritableDirectory(targetDir) ||
                !DownloadDirectorySupport.ensureWritableDirectory(partFile.parentFile ?: targetDir)
            ) {
                throw LocalIoFailure(
                    "Finalize target directory unavailable before rename: ${destination.absolutePath}",
                    IOException("Download directory is not writable: ${targetDir?.absolutePath}"),
                )
            }
            try {
                moveAction(partFile, destination)
                metaFile.delete()
                onFinalized(destination)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: FileSystemException) {
                val directoryUnavailable =
                    e is NoSuchFileException ||
                        !partFile.exists() ||
                        !DownloadDirectorySupport.ensureWritableDirectory(targetDir)
                if (directoryUnavailable) {
                    throw LocalIoFailure(
                        "Cannot rename ${partFile.name}; local directory is unavailable",
                        e,
                    )
                }
                lastLockError = e
                val delayMs = backoffDelaysMs.getOrNull(attempt) ?: break
                delayFn(delayMs)
            } catch (e: IOException) {
                throw LocalIoFailure(
                    "Cannot rename ${partFile.name}; local filesystem failure",
                    e,
                )
            }
        }
        reportLocked(partFile, destination, downloadId, lastLockError)
        throw DownloadFailureException(
            failureCode = FailureCode.ResourceStuck,
            message =
                "Destination file remained locked after ${backoffDelaysMs.size} rename retries: " +
                    destination.absolutePath,
            cause = lastLockError,
        )
    }

    private fun reportLocked(
        partFile: File,
        destination: File,
        downloadId: String,
        error: FileSystemException?,
    ) {
        reporter.report(
            SchedulingFallbackEvent(
                fallbackKind = FALLBACK_FINALIZE_LOCKED,
                severity = DiagnosticSeverity.WARN,
                outcome = "failed",
                detailCode = FailureCode.ResourceStuck.wireName,
                operationId = "dl:$downloadId",
                stage = "download-atomic-finalize",
                extraData =
                    mapOf(
                        "partFile" to partFile.name,
                        "destination" to destination.absolutePath,
                        "retries" to backoffDelaysMs.size.toString(),
                        "error" to (error?.message ?: error?.javaClass?.simpleName.orEmpty()),
                    ),
            ),
        )
    }

    companion object {
        val DEFAULT_BACKOFF_DELAYS_MS: List<Long> = listOf(100L, 300L, 800L)
        const val FALLBACK_FINALIZE_LOCKED = "DownloadFinalizeLocked"
    }
}
