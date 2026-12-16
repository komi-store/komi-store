package zed.rainxch.core.data.download

import kotlinx.coroutines.CancellationException
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.system.DownloadOrchestrator

data class AutoUpdateBatchOutcome(
    val successfulApps: List<String>,
    val failedApps: List<String>,
    val yieldedToForeground: Boolean,
    val remainingApps: List<String>,
)

// Coordinates background auto-update batches so foreground UI work or manual downloads are
// never starved: an active asset transfer always finishes cleanly, while the next asset yields
// before starting and asks WorkManager to retry later without marking skipped apps as failed.
class AutoUpdateForegroundYieldPolicy(
    private val gateway: NetworkGateway? = null,
    private val downloadOrchestrator: DownloadOrchestrator? = null,
    private val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
) {
    fun shouldYieldBeforeNextAsset(): Boolean =
        gateway?.hasActiveForegroundWork() == true ||
            downloadOrchestrator?.hasActiveUserDownload() == true

    @Suppress("TooGenericExceptionCaught")
    suspend fun <T> runBatch(
        apps: List<T>,
        appNameOf: (T) -> String,
        onBeforeApp: suspend (index: Int, app: T) -> Unit = { _, _ -> },
        onUpdateApp: suspend (T) -> Unit,
        onAppFailed: suspend (T, Exception) -> Unit = { _, _ -> },
    ): AutoUpdateBatchOutcome {
        val successful = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for ((index, app) in apps.withIndex()) {
            if (shouldYieldBeforeNextAsset()) {
                val remaining = apps.subList(index, apps.size).map(appNameOf)
                reportYield(completedCount = successful.size, failedCount = failed.size, remainingCount = remaining.size)
                return AutoUpdateBatchOutcome(
                    successfulApps = successful,
                    failedApps = failed,
                    yieldedToForeground = true,
                    remainingApps = remaining,
                )
            }
            onBeforeApp(index, app)
            try {
                onUpdateApp(app)
                successful.add(appNameOf(app))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed.add(appNameOf(app))
                onAppFailed(app, e)
            }
        }
        return AutoUpdateBatchOutcome(
            successfulApps = successful,
            failedApps = failed,
            yieldedToForeground = false,
            remainingApps = emptyList(),
        )
    }

    private fun reportYield(
        completedCount: Int,
        failedCount: Int,
        remainingCount: Int,
    ) {
        reporter.report(
            zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent(
                fallbackKind = FALLBACK_YIELDED_TO_FOREGROUND,
                severity = DiagnosticSeverity.WARN,
                outcome = "yielded",
                detailCode = "foreground_contention",
                stage = "auto-update-batch",
                extraData =
                    mapOf(
                        "completed" to completedCount.toString(),
                        "failed" to failedCount.toString(),
                        "remaining" to remainingCount.toString(),
                    ),
            ),
        )
    }

    companion object {
        const val FALLBACK_YIELDED_TO_FOREGROUND = "AutoUpdateYieldedToForeground"

        @Suppress("LongParameterList", "ReturnCount")
        suspend fun verifyDigestOrDirectRefetch(
            appName: String,
            filePath: String,
            expectedDigest: String?,
            usedMirror: Boolean,
            digestVerifier: DigestVerifier,
            deleteFile: (String) -> Unit,
            directRefetch: suspend () -> String?,
        ): String {
            if (expectedDigest == null) return filePath
            val initialMismatch = digestVerifier.verify(filePath, expectedDigest) ?: return filePath
            deleteFile(filePath)
            if (!usedMirror) {
                error("Asset digest verification failed for $appName, blocking auto-update: $initialMismatch")
            }
            val directPath =
                directRefetch()
                    ?: error("Direct refetch file missing after digest mismatch for $appName")
            val directMismatch = digestVerifier.verify(directPath, expectedDigest)
            if (directMismatch != null) {
                deleteFile(directPath)
                error("Asset digest verification failed after direct refetch for $appName: $directMismatch")
            }
            return directPath
        }
    }
}
