package zed.rainxch.core.data.download

import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import java.io.File
import java.io.IOException

interface DownloadStoragePreflight {
    suspend fun ensureSpaceForDownload(
        targetDir: File,
        expectedTotalBytes: Long,
        reusablePartBytes: Long,
        downloadId: String,
    )
}

object NoOpDownloadStoragePreflight : DownloadStoragePreflight {
    override suspend fun ensureSpaceForDownload(
        targetDir: File,
        expectedTotalBytes: Long,
        reusablePartBytes: Long,
        downloadId: String,
    ) = Unit
}

fun remainingDownloadBytes(
    expectedTotalBytes: Long,
    reusablePartBytes: Long,
): Long = (expectedTotalBytes - reusablePartBytes.coerceAtLeast(0L)).coerceAtLeast(0L)

// Platform-neutral abstraction over Android StorageManager allocation APIs so the exact
// preflight and usableSpace-fallback state machine is testable on JVM without Robolectric.
interface StorageAllocationApi {
    fun getAllocatableBytes(targetDir: File): Long?

    fun allocateBytes(
        targetDir: File,
        bytes: Long,
    ): AllocationOutcome

    sealed interface AllocationOutcome {
        data object Allocated : AllocationOutcome

        data class OutOfSpace(
            val reason: String,
        ) : AllocationOutcome

        data class FallbackRequired(
            val reason: String,
        ) : AllocationOutcome
    }
}

class StorageManagerDownloadPreflight(
    private val allocationApi: StorageAllocationApi,
    private val usableSpaceProvider: (File) -> Long = { dir -> dir.usableSpace },
    private val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
) : DownloadStoragePreflight {
    @Suppress("ReturnCount")
    override suspend fun ensureSpaceForDownload(
        targetDir: File,
        expectedTotalBytes: Long,
        reusablePartBytes: Long,
        downloadId: String,
    ) {
        val remaining = remainingDownloadBytes(expectedTotalBytes, reusablePartBytes)
        if (remaining <= 0L) return

        val allocatable = allocationApi.getAllocatableBytes(targetDir)
        if (allocatable != null) {
            if (allocatable < remaining) {
                reportAndFail(
                    targetDir = targetDir,
                    downloadId = downloadId,
                    remainingBytes = remaining,
                    availableBytes = allocatable,
                    mode = "storage_manager_allocatable",
                )
            }
            when (val outcome = allocationApi.allocateBytes(targetDir, remaining)) {
                StorageAllocationApi.AllocationOutcome.Allocated -> {
                    return
                }

                is StorageAllocationApi.AllocationOutcome.OutOfSpace -> {
                    reportAndFail(
                        targetDir = targetDir,
                        downloadId = downloadId,
                        remainingBytes = remaining,
                        availableBytes = allocatable,
                        mode = "storage_manager_allocate_failed",
                        detail = outcome.reason,
                    )
                }

                is StorageAllocationApi.AllocationOutcome.FallbackRequired -> {
                    // Fall through to mandatory usableSpace verification without skipping preflight.
                }
            }
        }

        val usable = usableSpaceProvider(targetDir)
        if (usable < remaining) {
            reportAndFail(
                targetDir = targetDir,
                downloadId = downloadId,
                remainingBytes = remaining,
                availableBytes = usable,
                mode = "usable_space_fallback",
            )
        }
    }

    private fun reportAndFail(
        targetDir: File,
        downloadId: String,
        remainingBytes: Long,
        availableBytes: Long,
        mode: String,
        detail: String? = null,
    ): Nothing {
        val extra =
            buildMap {
                put("targetDir", targetDir.absolutePath)
                put("remainingBytes", remainingBytes.toString())
                put("availableBytes", availableBytes.toString())
                put("mode", mode)
                if (detail != null) put("detail", detail)
            }
        reporter.report(
            SchedulingFallbackEvent(
                fallbackKind = FALLBACK_INSUFFICIENT_STORAGE,
                severity = DiagnosticSeverity.WARN,
                outcome = "failed",
                detailCode = FailureCode.InsufficientStorage.wireName,
                operationId = "dl:$downloadId",
                stage = "download-storage-preflight",
                extraData = extra,
            ),
        )
        throw DownloadFailureException(
            failureCode = FailureCode.InsufficientStorage,
            message =
                "Insufficient storage in ${targetDir.absolutePath}: " +
                    "need $remainingBytes bytes, available $availableBytes bytes",
            cause = detail?.let { IOException(it) },
        )
    }

    companion object {
        const val FALLBACK_INSUFFICIENT_STORAGE = "DownloadInsufficientStorage"
    }
}
