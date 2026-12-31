package zed.rainxch.core.data.services

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import zed.rainxch.core.data.local.db.dao.ExternalLinkDao
import zed.rainxch.core.data.network.BackgroundRequest
import zed.rainxch.core.data.scheduling.shouldRetryUpdateCheck
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.model.installation.InstallerType
import zed.rainxch.core.domain.model.installation.hasActualUpdate
import zed.rainxch.core.domain.model.installation.isRebuiltUpdate
import zed.rainxch.core.domain.model.installation.isRecheckPending
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.UpdateSummary
import zed.rainxch.core.domain.scheduling.UpdateTasks
import zed.rainxch.core.domain.system.DatabaseRecoverySource
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase

class UpdateCheckWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params),
    KoinComponent {
    private val installedAppsRepository: InstalledAppsRepository by inject()
    private val updateTasks: UpdateTasks by inject()
    private val syncInstalledAppsUseCase: SyncInstalledAppsUseCase by inject()
    private val tweaksRepository: TweaksRepository by inject()
    private val externalImportRepository: ExternalImportRepository by inject()
    private val externalLinkDao: ExternalLinkDao by inject()
    private val packageMonitor: PackageMonitor by inject()
    private val databaseRecoverySource: DatabaseRecoverySource by inject()

    override suspend fun doWork(): Result =
        withContext(BackgroundRequest()) {
            try {
                runCheck()
            } finally {
                flushDiagnostics()
            }
        }

    private fun diagnosticReporter(): DiagnosticReporter =
        runCatching { getKoin().getOrNull<DiagnosticReporter>() }.getOrNull() ?: NoOpDiagnosticReporter

    private suspend fun flushDiagnostics() {
        val reporter = diagnosticReporter()
        withContext(NonCancellable) {
            try {
                reporter.flush()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Diagnostics must never fail the worker's result.
            }
        }
    }

    @Suppress("LongMethod", "NestedBlockDepth", "CyclomaticComplexMethod")
    private suspend fun runCheck(): Result =
        try {
            Logger.i { "UpdateCheckWorker: Starting periodic update check" }
            cleanupOrphanedSessionsSafely()

            val syncResult = syncInstalledAppsUseCase()
            if (syncResult.isFailure) {
                Logger.w { "UpdateCheckWorker: Sync had issues: ${syncResult.exceptionOrNull()?.message}" }
            }

            val reporter = diagnosticReporter()
            val outcome =
                awaitUpdateCheckWithQueuedBudget(
                    handle =
                        updateTasks
                            .checkAll(demand = TaskDemand.NormalProgress, userInitiated = false),
                    reporter = reporter,
                )
            val appsWithUpdates =
                installedAppsRepository
                    .getAppsWithUpdates()
                    .first()
                    .filter { it.hasActualUpdate() && !it.isRecheckPending && !isPackageArchived(it.packageName) }
            val needsRetry =
                outcome == null ||
                    shouldRetryUpdateCheck(outcome)
            if (needsRetry) {
                Logger.w {
                    "UpdateCheckWorker: Check produced no usable completions " +
                        "(timedOut=${outcome == null}, knownUpdates=${appsWithUpdates.size})"
                }
                if (appsWithUpdates.isEmpty()) {
                    val retrying = runAttemptCount < MAX_RETRY_ATTEMPTS
                    if (retrying && hasCooldownFailure(outcome)) {
                        reporter.report(
                            SchedulingFallbackEvent(
                                fallbackKind = "WorkerCooldownRetry",
                                severity = DiagnosticSeverity.INFO,
                                outcome = "retry",
                                stage = "update-check-worker",
                                taskKey = WORK_NAME,
                                detailCode = FailureCode.CooldownActive.wireName,
                                extraData =
                                    mapOf(
                                        "runAttempt" to runAttemptCount.toString(),
                                        "knownUpdates" to "0",
                                    ),
                            ),
                        )
                    }
                    return if (retrying) {
                        Result.retry()
                    } else {
                        Result.failure()
                    }
                }
            }

            if (appsWithUpdates.isNotEmpty()) {
                dispatchDetectedUpdates(appsWithUpdates)
            } else {
                Logger.d { "UpdateCheckWorker: No updates available" }
            }

            runPeriodicExternalDeltaScan()

            Logger.i { "UpdateCheckWorker: Periodic update check completed successfully" }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e { "UpdateCheckWorker: Update check failed: ${e.message}" }
            if (runAttemptCount < MAX_RETRY_ATTEMPTS) {
                Result.retry()
            } else {
                Result.failure()
            }
        }

    private suspend fun runPeriodicExternalDeltaScan() {
        try {
            val installed = packageMonitor.getAllInstalledPackageNames()
            if (installed.isEmpty()) {
                return
            }

            val trackedFlow = installedAppsRepository.getAllInstalledApps().first()
            val tracked = trackedFlow.map { it.packageName }.toSet()

            val permanent =
                (
                    externalLinkDao.getDoNotRescanPackageNames() +
                        externalLinkDao.getActiveSkippedPackageNames(System.currentTimeMillis())
                ).toSet()

            val delta = (installed - tracked - permanent).take(MAX_DELTA_PACKAGES).toSet()
            if (delta.isEmpty()) {
                Logger.d { "UpdateCheckWorker: external delta scan empty" }
                return
            }

            Logger.d { "UpdateCheckWorker: external delta scan ${delta.size} package(s)" }
            externalImportRepository.runDeltaScan(delta)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w { "UpdateCheckWorker: external delta scan failed: ${e.message}" }
        }
    }

    private fun hasCooldownFailure(outcome: TaskOutcome<UpdateSummary>?): Boolean =
        when (outcome) {
            is TaskOutcome.Failed -> {
                outcome.error.code == FailureCode.CooldownActive
            }

            is TaskOutcome.Completed -> {
                val summary = outcome.value
                summary.total > 0 &&
                    summary.completed == 0 &&
                    summary.results.any { result ->
                        (result.outcome as? TaskOutcome.Failed)?.error?.code == FailureCode.CooldownActive
                    }
            }

            TaskOutcome.Cancelled, null -> {
                false
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun cleanupOrphanedSessionsSafely() {
        try {
            val pendingPackages =
                installedAppsRepository
                    .getAllInstalledApps()
                    .first()
                    .filter { it.isPendingInstall }
                    .map { it.packageName }
                    .toSet()
            if (databaseRecoverySource.isTemporarySession) return
            AndroidInstaller.cleanupOrphanedSessions(
                context = applicationContext,
                pendingPackages = pendingPackages,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w { "UpdateCheckWorker: Orphaned session cleanup failed: ${e.message}" }
        }
    }

    private suspend fun isPackageArchived(packageName: String): Boolean =
        try {
            packageMonitor.getInstalledPackageInfo(packageName)?.isArchived == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    private suspend fun dispatchDetectedUpdates(appsWithUpdates: List<zed.rainxch.core.domain.model.installation.InstalledApp>) {
        val installerType = tweaksRepository.getInstallerType().first()
        val isSilentBackend =
            installerType == InstallerType.SHIZUKU ||
                installerType == InstallerType.DHIZUKU ||
                installerType == InstallerType.ROOT
        val silentAutoUpdateEnabled = tweaksRepository.getAutoUpdateEnabled().first()
        val defaultAutoUpdateEnabled = tweaksRepository.getDefaultInstallerAutoUpdateEnabled().first()
        val allowMetered = tweaksRepository.getAutoUpdateAllowMetered().first()
        // The queued installs wait for Wi-Fi, which may never come on this phone.
        val waitsForWifi = !allowMetered && applicationContext.isActiveNetworkMetered()
        when {
            silentAutoUpdateEnabled && isSilentBackend -> {
                val (rebuiltUpdates, autoUpdatable) = appsWithUpdates.partition { it.isRebuiltUpdate }
                showUpdateNotification(if (waitsForWifi) appsWithUpdates else rebuiltUpdates)
                if (autoUpdatable.isNotEmpty()) {
                    Logger.i {
                        "UpdateCheckWorker: Auto-update enabled with $installerType, " +
                            "scheduling AutoUpdateWorker for ${autoUpdatable.size} apps"
                    }
                    UpdateScheduler.scheduleAutoUpdate(applicationContext, allowMetered = allowMetered)
                }
            }

            defaultAutoUpdateEnabled && installerType == InstallerType.DEFAULT -> {
                val (ownedAutoUpdatable, notifyUpdates) =
                    appsWithUpdates.partition { app ->
                        !app.isRebuiltUpdate &&
                            applicationContext.ownsUnattendedUpdateFor(app.packageName)
                    }
                showUpdateNotification(if (waitsForWifi) appsWithUpdates else notifyUpdates)
                if (ownedAutoUpdatable.isNotEmpty()) {
                    Logger.i {
                        "UpdateCheckWorker: Auto-update enabled with DEFAULT, " +
                            "scheduling AutoUpdateWorker for ${ownedAutoUpdatable.size} owned app(s)"
                    }
                    UpdateScheduler.scheduleAutoUpdate(applicationContext, allowMetered = allowMetered)
                }
            }

            else -> {
                showUpdateNotification(appsWithUpdates)
            }
        }
    }

    private suspend fun showUpdateNotification(appsWithUpdates: List<zed.rainxch.core.domain.model.installation.InstalledApp>) {
        UpdateNotificationHelper.showUpdatesAvailable(
            context = applicationContext,
            appsWithUpdates = appsWithUpdates,
            tag = "UpdateCheckWorker",
        )
    }

    companion object {
        const val WORK_NAME = "github_store_update_check"
        private const val MAX_DELTA_PACKAGES = 50
        private const val MAX_RETRY_ATTEMPTS = 3
    }
}
