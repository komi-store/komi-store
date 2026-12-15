package zed.rainxch.core.data.download

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.network.DownloadDirectoryStatus
import zed.rainxch.core.domain.network.DownloadTargetResolver
import zed.rainxch.core.domain.network.DownloadTargetSnapshot
import zed.rainxch.core.domain.network.TargetDirectoryStatus
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import java.io.File

// Resolves download targets from an optional user-selected directory or the platform default.
// A custom directory that is invalid/unwritable (or not a local app-controlled directory) is
// never used for staging; the resolver safely falls back to the default and records both a
// diagnostic event and an observable status for the Tweaks UI.
@Suppress("ReturnCount")
class DefaultDownloadTargetResolver(
    private val defaultDirProvider: () -> String,
    private val customDirProvider: () -> String? = { null },
    private val directoryProbe: (File) -> TargetDirectoryStatus = ::defaultDirectoryProbe,
    private val customDirectoryAllowed: (String) -> Boolean = { true },
    private val diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
    private val internalFallbackActiveProvider: () -> Boolean = { false },
) : DownloadTargetResolver {
    private val status = MutableStateFlow(DownloadDirectoryStatus())

    override fun observeDownloadDirectoryStatus(): Flow<DownloadDirectoryStatus> = status.asStateFlow()

    override suspend fun resolveForNewDownload(): DownloadTargetSnapshot {
        val configured = customDirProvider()?.trim()?.takeIf { it.isNotEmpty() }
        val internalActive = internalFallbackActiveProvider()
        if (configured != null) {
            val customStatus = validateCustomDirectory(configured)
            if (customStatus == TargetDirectoryStatus.Ready) {
                status.value =
                    DownloadDirectoryStatus(
                        configuredDirectory = configured,
                        effectiveDirectory = configured,
                        isCustomDirectory = true,
                        isInternalFallbackActive = internalActive,
                    )
                return DownloadTargetSnapshot(directoryPath = configured, isCustomDirectory = true)
            }

            val reason = (customStatus as TargetDirectoryStatus.Unavailable).reason
            val fallbackPath = defaultDirProvider().trim()
            status.value =
                DownloadDirectoryStatus(
                    configuredDirectory = configured,
                    effectiveDirectory = fallbackPath,
                    isCustomDirectory = false,
                    isInternalFallbackActive = internalActive,
                    fallbackReason = reason,
                )
            diagnosticReporter.report(
                SchedulingFallbackEvent(
                    fallbackKind = FALLBACK_CUSTOM_DIR,
                    severity = DiagnosticSeverity.WARN,
                    outcome = "recovered",
                    detailCode = FailureCode.InsufficientStorage.wireName,
                    stage = "download-target-resolve-custom",
                    extraData =
                        mapOf(
                            "configuredDir" to configured,
                            "fallbackDir" to fallbackPath,
                            "reason" to reason,
                        ),
                ),
            )
            return DownloadTargetSnapshot(directoryPath = fallbackPath, isCustomDirectory = false)
        }

        val defaultPath = defaultDirProvider().trim()
        status.value =
            DownloadDirectoryStatus(
                configuredDirectory = null,
                effectiveDirectory = defaultPath,
                isCustomDirectory = false,
                isInternalFallbackActive = internalActive,
            )
        return DownloadTargetSnapshot(directoryPath = defaultPath, isCustomDirectory = false)
    }

    override suspend fun verifyWritable(snapshot: DownloadTargetSnapshot): TargetDirectoryStatus {
        val path = snapshot.directoryPath.trim()
        if (path.isEmpty()) {
            return TargetDirectoryStatus.Unavailable("Empty target directory path")
        }
        return if (snapshot.isCustomDirectory) {
            validateCustomDirectory(path)
        } else {
            directoryProbe(File(path))
        }
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun validateCustomDirectory(path: String): TargetDirectoryStatus {
        if (path.contains("://") || path.startsWith("content:", ignoreCase = true)) {
            return TargetDirectoryStatus.Unavailable(
                "Custom download directory must be a local filesystem directory, not a URI: $path",
            )
        }
        if (!customDirectoryAllowed(path)) {
            return TargetDirectoryStatus.Unavailable(
                "Custom download directory is not an app-controlled registered location: $path",
            )
        }
        val dir =
            try {
                File(path)
            } catch (e: Exception) {
                return TargetDirectoryStatus.Unavailable(e.message ?: "Invalid custom download directory")
            }
        if (!dir.isAbsolute) {
            return TargetDirectoryStatus.Unavailable(
                "Custom download directory must be an absolute path: $path",
            )
        }
        if (!dir.isDirectory) {
            return TargetDirectoryStatus.Unavailable(
                "Custom download directory does not exist: ${dir.absolutePath}",
            )
        }
        return directoryProbe(dir)
    }

    companion object {
        const val FALLBACK_CUSTOM_DIR = "DownloadCustomDirFallback"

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
