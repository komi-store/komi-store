package zed.rainxch.core.data.download

import android.content.Context
import android.os.storage.StorageManager
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import java.io.File
import java.io.IOException

// Android storage preflight: uses StorageManager.getAllocatableBytes/allocateBytes on API 26+
// so OS-managed reclaimable cache can be accounted for without touching BrowsingCache, and
// falls back strictly to File.usableSpace when StorageManager allocation is unavailable.
class AndroidDownloadStoragePreflight(
    context: Context,
    reporter: DiagnosticReporter = NoOpDiagnosticReporter,
) : DownloadStoragePreflight {
    private val delegate =
        StorageManagerDownloadPreflight(
            allocationApi = AndroidSystemStorageAllocationApi(context.applicationContext),
            usableSpaceProvider = { dir -> resolveExistingAnchor(dir).usableSpace },
            reporter = reporter,
        )

    override suspend fun ensureSpaceForDownload(
        targetDir: File,
        expectedTotalBytes: Long,
        reusablePartBytes: Long,
        downloadId: String,
    ) {
        delegate.ensureSpaceForDownload(targetDir, expectedTotalBytes, reusablePartBytes, downloadId)
    }

    private class AndroidSystemStorageAllocationApi(
        private val context: Context,
    ) : StorageAllocationApi {
        @Suppress("TooGenericExceptionCaught")
        override fun getAllocatableBytes(targetDir: File): Long? {
            val storageManager = context.getSystemService(StorageManager::class.java)
            return if (storageManager == null) {
                null
            } else {
                try {
                    val anchor = resolveExistingAnchor(targetDir)
                    val uuid = storageManager.getUuidForPath(anchor)
                    storageManager.getAllocatableBytes(uuid)
                } catch (_: Exception) {
                    null
                }
            }
        }

        @Suppress("TooGenericExceptionCaught")
        override fun allocateBytes(
            targetDir: File,
            bytes: Long,
        ): StorageAllocationApi.AllocationOutcome {
            val storageManager = context.getSystemService(StorageManager::class.java)
            return if (storageManager == null) {
                StorageAllocationApi.AllocationOutcome.FallbackRequired("storage_manager_unavailable")
            } else {
                try {
                    val anchor = resolveExistingAnchor(targetDir)
                    val uuid = storageManager.getUuidForPath(anchor)
                    storageManager.allocateBytes(uuid, bytes)
                    StorageAllocationApi.AllocationOutcome.Allocated
                } catch (e: IOException) {
                    StorageAllocationApi.AllocationOutcome.OutOfSpace(e.message ?: "allocateBytes IOException")
                } catch (e: Exception) {
                    StorageAllocationApi.AllocationOutcome.FallbackRequired(e.message ?: "allocateBytes fallback")
                }
            }
        }
    }

    private companion object {
        fun resolveExistingAnchor(dir: File): File {
            var current: File? = dir
            while (current != null && !current.exists()) {
                current = current.parentFile
            }
            return current ?: dir
        }
    }
}
