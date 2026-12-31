package zed.rainxch.core.data.download

import kotlinx.coroutines.CancellationException
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec

enum class AutoUpdateItemOutcome {
    UPDATED,
    PENDING_USER_ACTION,
    SKIPPED,
}

data class AutoUpdateBatchOutcome(
    val successfulApps: List<String>,
    val failedApps: List<String>,
    val yieldedToForeground: Boolean,
    val remainingApps: List<String>,
    val pendingUserActionApps: List<String> = emptyList(),
)

data class VerifiedAutoUpdateDownload(
    val filePath: String,
    val refreshedSpec: DownloadSpec? = null,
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

    suspend fun <T> runBatch(
        apps: List<T>,
        appNameOf: (T) -> String,
        onBeforeApp: suspend (index: Int, app: T) -> Unit = { _, _ -> },
        onUpdateApp: suspend (T) -> Unit,
        onAppFailed: suspend (T, Exception) -> Unit = { _, _ -> },
    ): AutoUpdateBatchOutcome =
        runBatchClassified(
            apps = apps,
            appNameOf = appNameOf,
            onBeforeApp = onBeforeApp,
            onUpdateApp = { app ->
                onUpdateApp(app)
                AutoUpdateItemOutcome.UPDATED
            },
            onAppFailed = onAppFailed,
        )

    @Suppress("TooGenericExceptionCaught")
    suspend fun <T> runBatchClassified(
        apps: List<T>,
        appNameOf: (T) -> String,
        onBeforeApp: suspend (index: Int, app: T) -> Unit = { _, _ -> },
        onUpdateApp: suspend (T) -> AutoUpdateItemOutcome,
        onAppFailed: suspend (T, Exception) -> Unit = { _, _ -> },
    ): AutoUpdateBatchOutcome {
        val successful = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val pendingUserAction = mutableListOf<String>()
        for ((index, app) in apps.withIndex()) {
            if (shouldYieldBeforeNextAsset()) {
                val remaining = apps.subList(index, apps.size).map(appNameOf)
                reportYield(completedCount = successful.size, failedCount = failed.size, remainingCount = remaining.size)
                return AutoUpdateBatchOutcome(
                    successfulApps = successful,
                    failedApps = failed,
                    yieldedToForeground = true,
                    remainingApps = remaining,
                    pendingUserActionApps = pendingUserAction,
                )
            }
            onBeforeApp(index, app)
            try {
                when (onUpdateApp(app)) {
                    AutoUpdateItemOutcome.UPDATED -> successful.add(appNameOf(app))
                    AutoUpdateItemOutcome.PENDING_USER_ACTION -> pendingUserAction.add(appNameOf(app))
                    AutoUpdateItemOutcome.SKIPPED -> Unit
                }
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
            pendingUserActionApps = pendingUserAction,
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
        ): String =
            verifyDigestWithSourceRefetch(
                appName = appName,
                filePath = filePath,
                expectedDigest = expectedDigest,
                usedMirror = usedMirror,
                digestVerifier = digestVerifier,
                deleteFile = deleteFile,
                refetchOutcome = { AssetRefetchOutcome.Unchanged },
                directRefetch = { _ -> directRefetch() },
            ).filePath

        @Suppress("LongParameterList", "ReturnCount")
        suspend fun verifyDigestWithSourceRefetch(
            appName: String,
            filePath: String,
            expectedDigest: String?,
            usedMirror: Boolean,
            digestVerifier: DigestVerifier,
            deleteFile: (String) -> Unit,
            refetchOutcome: suspend () -> AssetRefetchOutcome,
            directRefetch: suspend (DownloadSpec?) -> String?,
        ): VerifiedAutoUpdateDownload {
            val canonicalExpected =
                ArtifactDigest.canonical(expectedDigest)
                    ?: return VerifiedAutoUpdateDownload(filePath = filePath)
            val initialMismatch =
                digestVerifier.verify(filePath, canonicalExpected)
                    ?: return VerifiedAutoUpdateDownload(filePath = filePath)

            return when (val outcome = refetchOutcome()) {
                is AssetRefetchOutcome.Moved -> {
                    verifyMovedAutoUpdateAsset(
                        appName = appName,
                        filePath = filePath,
                        movedSpec = outcome.spec,
                        digestVerifier = digestVerifier,
                        deleteFile = deleteFile,
                        directRefetch = directRefetch,
                    )
                }

                AssetRefetchOutcome.Unchanged, AssetRefetchOutcome.Removed -> {
                    verifyUnchangedAutoUpdateAsset(
                        appName = appName,
                        filePath = filePath,
                        canonicalExpected = canonicalExpected,
                        initialMismatch = initialMismatch,
                        usedMirror = usedMirror,
                        digestVerifier = digestVerifier,
                        deleteFile = deleteFile,
                        directRefetch = directRefetch,
                    )
                }

                is AssetRefetchOutcome.Unverifiable -> {
                    verifyUnverifiableAutoUpdateAsset(
                        appName = appName,
                        filePath = filePath,
                        canonicalExpected = canonicalExpected,
                        outcome = outcome,
                        usedMirror = usedMirror,
                        digestVerifier = digestVerifier,
                        deleteFile = deleteFile,
                        directRefetch = directRefetch,
                    )
                }
            }
        }

        @Suppress("LongParameterList", "ReturnCount")
        private suspend fun verifyMovedAutoUpdateAsset(
            appName: String,
            filePath: String,
            movedSpec: DownloadSpec,
            digestVerifier: DigestVerifier,
            deleteFile: (String) -> Unit,
            directRefetch: suspend (DownloadSpec?) -> String?,
        ): VerifiedAutoUpdateDownload {
            val movedDigest = ArtifactDigest.canonical(movedSpec.asset.digest)
            if (movedDigest != null && digestVerifier.verify(filePath, movedDigest) == null) {
                return VerifiedAutoUpdateDownload(filePath = filePath, refreshedSpec = movedSpec)
            }
            deleteFile(filePath)
            val directPath =
                directRefetch(movedSpec)
                    ?: error("Direct refetch file missing after upstream rebuild for $appName")
            if (movedDigest != null) {
                val directMismatch = digestVerifier.verify(directPath, movedDigest)
                if (directMismatch != null) {
                    deleteFile(directPath)
                    error("Asset digest verification failed after direct refetch for $appName: $directMismatch")
                }
            }
            return VerifiedAutoUpdateDownload(filePath = directPath, refreshedSpec = movedSpec)
        }

        @Suppress("LongParameterList")
        private suspend fun verifyUnchangedAutoUpdateAsset(
            appName: String,
            filePath: String,
            canonicalExpected: String,
            initialMismatch: String,
            usedMirror: Boolean,
            digestVerifier: DigestVerifier,
            deleteFile: (String) -> Unit,
            directRefetch: suspend (DownloadSpec?) -> String?,
        ): VerifiedAutoUpdateDownload {
            deleteFile(filePath)
            if (!usedMirror) {
                error("Asset digest verification failed for $appName, blocking auto-update: $initialMismatch")
            }
            val directPath =
                directRefetch(null)
                    ?: error("Direct refetch file missing after digest mismatch for $appName")
            val directMismatch = digestVerifier.verify(directPath, canonicalExpected)
            if (directMismatch != null) {
                deleteFile(directPath)
                error("Asset digest verification failed after direct refetch for $appName: $directMismatch")
            }
            return VerifiedAutoUpdateDownload(filePath = directPath)
        }

        @Suppress("LongParameterList")
        private suspend fun verifyUnverifiableAutoUpdateAsset(
            appName: String,
            filePath: String,
            canonicalExpected: String,
            outcome: AssetRefetchOutcome.Unverifiable,
            usedMirror: Boolean,
            digestVerifier: DigestVerifier,
            deleteFile: (String) -> Unit,
            directRefetch: suspend (DownloadSpec?) -> String?,
        ): VerifiedAutoUpdateDownload {
            deleteFile(filePath)
            if (usedMirror) {
                val directPath = directRefetch(null)
                if (directPath != null && digestVerifier.verify(directPath, canonicalExpected) == null) {
                    return VerifiedAutoUpdateDownload(filePath = directPath)
                }
                if (directPath != null) deleteFile(directPath)
            }
            error(
                "Unable to verify latest release checksum for $appName (${outcome.failureCode.wireName})",
            )
        }
    }
}
