package zed.rainxch.core.data.download

import java.io.File
import java.io.IOException

// Android's default download directory lives under getExternalFilesDir(). Some aggressive OEM
// ROMs delete that directory seconds after it is created. When the default target is used, a
// local directory failure can switch the same download to the app's internal downloads directory
// once; custom user-selected targets must never be silently redirected.
interface DownloadDirectoryFallback {
    fun resolveDefaultDirectory(): File

    fun internalDirectory(): File

    fun isInternalFallbackActive(): Boolean

    fun activateInternalFallback()
}

object DownloadDirectoryFallbackKeys {
    const val INTERNAL_FALLBACK_ACTIVE = "download_internal_fallback_active"
}

object DownloadDirectoryFallbackKinds {
    const val EXTERNAL_DIR_FALLBACK = "DownloadExternalDirFallback"
    const val LOCAL_DIR_UNAVAILABLE = "DownloadLocalDirUnavailable"
}

object DownloadDirectorySupport {
    // Idempotent, cheap enough to run before every local download I/O. Callers treat false as a
    // local failure and never as remote host evidence.
    fun ensureWritableDirectory(dir: File): Boolean =
        try {
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                false
            } else {
                dir.isDirectory && dir.canWrite()
            }
        } catch (_: Throwable) {
            false
        }

    fun ensureWritableDirectoryOrThrow(dir: File) {
        if (!ensureWritableDirectory(dir)) {
            throw LocalIoFailure(
                "Download directory is not writable: ${dir.absolutePath}",
                IOException("Cannot create or write download directory: ${dir.absolutePath}"),
            )
        }
    }

    fun requireParentDirectory(file: File): File =
        file.parentFile ?: file.absoluteFile.parentFile ?: throw LocalIoFailure(
            "Download file has no parent directory: ${file.absolutePath}",
            IOException("No parent directory for download file: ${file.absolutePath}"),
        )
}
