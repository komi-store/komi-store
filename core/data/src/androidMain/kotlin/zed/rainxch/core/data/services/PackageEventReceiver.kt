package zed.rainxch.core.data.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import zed.rainxch.core.data.local.db.dao.ExternalLinkDao
import zed.rainxch.core.data.network.BackgroundRequest
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.installation.PendingInstallResolution
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.installation.externalInstallUpdateFlag
import zed.rainxch.core.domain.model.installation.hasPendingIdentity
import zed.rainxch.core.domain.model.installation.isInstalledAfterBinding
import zed.rainxch.core.domain.model.installation.pendingInstallResolution
import zed.rainxch.core.domain.model.installation.tagForObservedBuild
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.settlePendingInstall
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.ExternalLinkState
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.PendingInstallNotifier
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.utils.VersionVerdict
import zed.rainxch.core.domain.utils.resolveExternalInstallVerdict
import java.util.concurrent.ConcurrentHashMap

class PackageEventReceiver() :
    BroadcastReceiver(),
    KoinComponent {
    private val installedAppsRepositoryKoin: InstalledAppsRepository by inject()
    private val packageMonitorKoin: PackageMonitor by inject()
    private val appScopeKoin: CoroutineScope by inject()
    private val externalImportRepositoryKoin: ExternalImportRepository by inject()
    private val externalLinkDaoKoin: ExternalLinkDao by inject()
    private val systemInstallSerializerKoin: SystemInstallSerializer by inject()

    private var explicitRepository: InstalledAppsRepository? = null
    private var explicitMonitor: PackageMonitor? = null
    private var explicitExternalImport: ExternalImportRepository? = null
    private var explicitExternalLinkDao: ExternalLinkDao? = null
    private var explicitAppScope: CoroutineScope? = null
    private var explicitSystemInstallSerializer: SystemInstallSerializer? = null
    private var explicitDiagnosticReporter: DiagnosticReporter? = null
    internal var explicitPendingInstallNotifier: PendingInstallNotifier? = null
    private var backfillWaitMs: Long = DEFAULT_BACKFILL_WAIT_MS

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    constructor(
        installedAppsRepository: InstalledAppsRepository,
        packageMonitor: PackageMonitor,
        externalImportRepository: ExternalImportRepository,
        externalLinkDao: ExternalLinkDao,
        appScope: CoroutineScope,
        systemInstallSerializer: SystemInstallSerializer,
        backfillWaitMs: Long = DEFAULT_BACKFILL_WAIT_MS,
        diagnosticReporter: DiagnosticReporter? = null,
    ) : this() {
        this.explicitRepository = installedAppsRepository
        this.explicitMonitor = packageMonitor
        this.explicitExternalImport = externalImportRepository
        this.explicitExternalLinkDao = externalLinkDao
        this.explicitAppScope = appScope
        this.explicitSystemInstallSerializer = systemInstallSerializer
        this.backfillWaitMs = backfillWaitMs
        this.explicitDiagnosticReporter = diagnosticReporter
    }

    private fun getRepository(): InstalledAppsRepository = explicitRepository ?: installedAppsRepositoryKoin

    private fun getMonitor(): PackageMonitor = explicitMonitor ?: packageMonitorKoin

    private fun getExternalImport(): ExternalImportRepository = explicitExternalImport ?: externalImportRepositoryKoin

    private fun getExternalLinkDao(): ExternalLinkDao = explicitExternalLinkDao ?: externalLinkDaoKoin

    private fun getSystemInstallSerializer(): SystemInstallSerializer = explicitSystemInstallSerializer ?: systemInstallSerializerKoin

    private fun getBackstopScope(): CoroutineScope = explicitAppScope ?: runCatching { appScopeKoin }.getOrElse { scope }

    override fun onReceive(
        context: Context?,
        intent: Intent?,
    ) {
        val packageName =
            intent?.data?.schemeSpecificPart
                ?: if (intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                    context?.packageName
                } else {
                    null
                }
                ?: return

        Logger.d { "PackageEventReceiver: ${intent?.action} for $packageName" }

        // Keep the process alive until the DB settlement finishes. Doing the work in a
        // fire-and-forget launch lets Android kill the process as soon as onReceive returns.
        val pendingResult = goAsync()
        scope.launch {
            try {
                handlePackageEvent(intent?.action, packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(e) { "PackageEventReceiver: Failed to handle ${intent?.action}" }
            } finally {
                try {
                    flushDiagnostics()
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }

    private suspend fun flushDiagnostics() {
        val reporter =
            explicitDiagnosticReporter
                ?: runCatching { getKoin().getOrNull<DiagnosticReporter>() }.getOrNull()
                ?: return
        withContext(NonCancellable) {
            try {
                reporter.flush()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The receiver must still finish its goAsync result if diagnostics fail.
            }
        }
    }

    internal suspend fun handlePackageEvent(
        action: String?,
        packageName: String,
    ) {
        // Sample arrival before waiting on the per-package lock: a slow first backfill must not
        // make a concurrent broadcast look newer than the dedup window when it finally runs.
        val arrivedAtMs = SystemClock.elapsedRealtime()
        lockFor(packageName).withLock {
            if (isDuplicateEvent(action, packageName, arrivedAtMs)) {
                Logger.d { "PackageEventReceiver: skipping duplicate $action for $packageName" }
                return@withLock
            }
            when (action) {
                Intent.ACTION_PACKAGE_ADDED,
                Intent.ACTION_PACKAGE_REPLACED,
                Intent.ACTION_MY_PACKAGE_REPLACED,
                -> onPackageInstalled(packageName)

                Intent.ACTION_PACKAGE_FULLY_REMOVED -> onPackageRemoved(packageName)
            }
        }
    }

    @Suppress("ReturnCount")
    private fun isDuplicateEvent(
        action: String?,
        packageName: String,
        arrivedAtMs: Long,
    ): Boolean {
        if (action == null) return false
        val key = "$action|$packageName"
        synchronized(eventDedupLock) {
            val previous = recentEvents[key]
            if (previous != null && arrivedAtMs - previous < EVENT_DEDUP_WINDOW_MS) return true
            recentEvents[key] = arrivedAtMs
            if (recentEvents.size > MAX_DEDUP_ENTRIES) {
                val iterator = recentEvents.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (arrivedAtMs - entry.value >= EVENT_DEDUP_WINDOW_MS) iterator.remove()
                }
            }
        }
        return false
    }

    private suspend fun runBackfillBounded(block: suspend () -> Unit) {
        val job = getBackstopScope().launch(BackgroundRequest()) { block() }
        val joined = withTimeoutOrNull(backfillWaitMs) { job.join() }
        if (joined == null) {
            Logger.w {
                "PackageEventReceiver: backfill still running after ${backfillWaitMs}ms; " +
                    "continuing it in the app scope"
            }
        }
    }

    private suspend fun onPackageInstalled(packageName: String) {
        getSystemInstallSerializer().markCompleted(packageName)

        try {
            val repo = getRepository()
            val monitor = getMonitor()
            val app = repo.getAppByPackage(packageName)

            if (app != null) {
                handleTrackedInstall(packageName, app, repo, monitor)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e { "PackageEventReceiver error for $packageName: ${e.message}" }
        }

        runBackfillBounded {
            runCatching {
                val rescan = shouldRescan(packageName)
                if (rescan) {
                    getExternalImport().runDeltaScan(setOf(packageName))
                }
            }.onFailure {
                Logger.w(it) { "Delta scan failed for $packageName" }
            }
        }
    }

    private suspend fun shouldRescan(packageName: String): Boolean {
        val tracked =
            runCatching { getRepository().getAppByPackage(packageName) }
                .getOrNull()
        if (tracked != null) return false
        val link = runCatching { getExternalLinkDao().get(packageName) }.getOrNull()
        val state = link?.state ?: return true
        return state != ExternalLinkState.MATCHED.name &&
            state != ExternalLinkState.NEVER_ASK.name
    }

    private suspend fun handleTrackedInstall(
        packageName: String,
        app: InstalledApp,
        repo: InstalledAppsRepository,
        monitor: PackageMonitor,
    ) {
        if (!app.isPendingInstall && !app.hasPendingIdentity) {
            handleExternalInstall(packageName, app, repo, monitor)
            return
        }
        val systemInfo = monitor.getInstalledPackageInfo(packageName)
        val resolution = app.pendingInstallResolution(systemInfo)
        when {
            resolution is PendingInstallResolution.Reached && systemInfo != null -> {
                settlePendingFromEvent(packageName, app, repo, resolution, systemInfo)
            }

            app.pendingInstallStartedAt == null -> {
                // Unhanded park whose target is not proven on the device: treat as external install.
                handleExternalInstall(packageName, app, repo, monitor)
            }

            else -> {
                Logger.i { "Kept parked install via broadcast (target not proven): $packageName" }
            }
        }
    }

    private suspend fun settlePendingFromEvent(
        packageName: String,
        app: InstalledApp,
        repo: InstalledAppsRepository,
        resolution: PendingInstallResolution.Reached,
        systemInfo: SystemPackageInfo,
    ) {
        val tag = resolution.resolvedTag
        repo.settlePendingInstall(
            packageName = packageName,
            reached = resolution,
            at = systemInfo.lastUpdateTime ?: System.currentTimeMillis(),
        )
        discardParkedBestEffort(packageName, app, repo)
        clearPendingNotificationBestEffort(packageName)
        getSystemInstallSerializer().releasePending(packageName)
        dismissOrchestratorEntriesBestEffort(packageName, app, tag)
        Logger.i {
            "Update settled via broadcast: $packageName (v${systemInfo.versionName}, tag=$tag)"
        }
    }

    private suspend fun discardParkedBestEffort(
        packageName: String,
        app: InstalledApp,
        repo: InstalledAppsRepository,
    ) {
        try {
            val disposal = repo.discardParkedInstall(packageName, app.pendingInstallFilePath)
            if (disposal == ParkedInstallDisposal.Retained) {
                Logger.w { "Parked install not fully discarded for $packageName; the next sync will retry" }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "Parked install not discarded for $packageName; the next sync will retry" }
        }
    }

    private fun clearPendingNotificationBestEffort(packageName: String) {
        val notifier =
            explicitPendingInstallNotifier ?: try {
                getKoin().getOrNull<PendingInstallNotifier>()
            } catch (_: Exception) {
                null
            }
        if (notifier != null) {
            try {
                notifier.clearPending(packageName)
            } catch (e: Exception) {
                Logger.w(e) { "Failed to clear pending notification for $packageName" }
            }
        }
    }

    private fun dismissOrchestratorEntriesBestEffort(
        packageName: String,
        app: InstalledApp,
        tag: String,
    ) {
        val orchestrator =
            try {
                getKoin().getOrNull<DownloadOrchestrator>()
            } catch (_: Exception) {
                null
            } ?: return
        orchestrator.dismiss(packageName)
        val aliasKey = "${app.repoOwner}/${app.repoName}"
        val aliasEntry = orchestrator.downloads.value[aliasKey]
        val matchesAlias =
            aliasEntry != null &&
                (aliasEntry.releaseTag == tag || aliasEntry.releaseTag == app.pendingInstallVersion) &&
                (app.pendingInstallAssetName == null || aliasEntry.assetName == app.pendingInstallAssetName)
        if (matchesAlias) {
            orchestrator.dismiss(aliasKey)
        }
    }

    private suspend fun handleExternalInstall(
        packageName: String,
        app: zed.rainxch.core.domain.model.installation.InstalledApp,
        repo: InstalledAppsRepository,
        monitor: PackageMonitor,
    ) {
        val systemInfo = monitor.getInstalledPackageInfo(packageName) ?: return
        val versionChanged =
            systemInfo.versionCode != app.installedVersionCode ||
                systemInfo.versionName != app.installedVersionName
        if (!versionChanged) {
            handleUnchangedVersion(packageName, app, repo, systemInfo)
            return
        }

        val verdict =
            resolveExternalInstallVerdict(
                app = app,
                newVersionName = systemInfo.versionName,
                newVersionCode = systemInfo.versionCode,
            )

        val newIsUpdateAvailable =
            when (verdict) {
                VersionVerdict.UP_TO_DATE -> false
                VersionVerdict.UPDATE_AVAILABLE -> true
                VersionVerdict.UNKNOWN -> app.isUpdateAvailable
            }

        val installedSigner = systemInfo.signingFingerprint

        repo.executeInTransaction {
            repo.updateInstalledVersion(
                packageName = packageName,
                installedVersion = app.tagForObservedBuild(systemInfo.versionName, systemInfo.versionCode),
                installedVersionName = systemInfo.versionName,
                installedVersionCode = systemInfo.versionCode,
                isUpdateAvailable = newIsUpdateAvailable,
            )
            // AutoUpdateWorker checks the signer only when one is stored, so an unreadable
            // signer (null) must never erase it.
            if (installedSigner != null && !installedSigner.equals(app.signingFingerprint, ignoreCase = true)) {
                repo.updateSigningFingerprint(packageName, installedSigner)
            }
            repo.clearInstallBinding(packageName)
        }

        Logger.i {
            "External version change via broadcast: $packageName " +
                "DB v${app.installedVersionName}(${app.installedVersionCode}) → " +
                "System v${systemInfo.versionName}(${systemInfo.versionCode}), " +
                "verdict=$verdict, updateAvailable=$newIsUpdateAvailable"
        }

        runBackfillBounded {
            try {
                repo.checkForUpdates(packageName)
                val refreshed = repo.getAppByPackage(packageName)
                if (refreshed != null) {
                    repo.updateInstalledVersion(
                        packageName = packageName,
                        installedVersion = refreshed.tagForObservedBuild(systemInfo.versionName, systemInfo.versionCode),
                        installedVersionName = systemInfo.versionName,
                        installedVersionCode = systemInfo.versionCode,
                        isUpdateAvailable =
                            refreshed.externalInstallUpdateFlag(
                                newVersionName = systemInfo.versionName,
                                newVersionCode = systemInfo.versionCode,
                            ),
                    )
                }
                Logger.d {
                    "External-install re-validation completed for $packageName"
                }
            } catch (e: Exception) {
                Logger.w {
                    "External-install re-validation failed for $packageName: ${e.message}"
                }
            }
        }
    }

    // Android sends ADDED and REPLACED for the same install, and Shizuku/Dhizuku write the
    // identity before the broadcast arrives. Only a system install timestamp newer than our
    // recorded binding proves that somebody else installed over it.
    private suspend fun handleUnchangedVersion(
        packageName: String,
        app: InstalledApp,
        repo: InstalledAppsRepository,
        systemInfo: SystemPackageInfo,
    ) {
        if (!app.isInstalledAfterBinding(systemInfo)) {
            Logger.d {
                "Broadcast touch with no version change: $packageName (v${systemInfo.versionName})"
            }
            return
        }
        // A same-version install happened after our binding: it is foreign, so the provenance
        // claim must go. Also clear the stale update flag before the backstop check, otherwise
        // the UI shows one forced update for an install that may already be the latest build.
        val installedSigner = systemInfo.signingFingerprint
        repo.executeInTransaction {
            repo.updateInstalledVersion(
                packageName = packageName,
                installedVersion = app.tagForObservedBuild(systemInfo.versionName, systemInfo.versionCode),
                installedVersionName = systemInfo.versionName,
                installedVersionCode = systemInfo.versionCode,
                isUpdateAvailable = false,
            )
            // AutoUpdateWorker checks the signer only when one is stored, so an unreadable
            // signer (null) must never erase it.
            if (installedSigner != null && !installedSigner.equals(app.signingFingerprint, ignoreCase = true)) {
                repo.updateSigningFingerprint(packageName, installedSigner)
            }
            repo.clearInstallBinding(packageName)
        }
        Logger.i {
            "Dropped the binding for $packageName: a same-version install happened " +
                "after the recorded binding"
        }
        runBackfillBounded {
            try {
                repo.checkForUpdates(packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(e) { "Backstop update check failed for $packageName" }
            }
        }
    }

    private suspend fun onPackageRemoved(packageName: String) {
        getSystemInstallSerializer().markCompleted(packageName)

        try {
            val repo = getRepository()
            val parkedPath = repo.getAppByPackage(packageName)?.pendingInstallFilePath
            var mayDropRow = parkedPath == null
            if (parkedPath != null) {
                val disposal =
                    try {
                        repo.discardParkedInstall(packageName, parkedPath)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logger.e(e) { "Parked file not discarded for $packageName; the row stays for the next sync" }
                        null
                    }
                mayDropRow = disposal == ParkedInstallDisposal.Discarded
                if (disposal == ParkedInstallDisposal.Retained) {
                    Logger.w {
                        "Parked file for $packageName survived the uninstall; the row stays for the next sync"
                    }
                }
            }
            if (mayDropRow) {
                repo.deleteInstalledApp(packageName)
            }
            runCatching { getExternalImport().unlink(packageName) }
                .onFailure { initialError ->
                    Logger.w(initialError) { "External link cleanup failed for $packageName; scheduling retry" }

                    getBackstopScope().launch {
                        kotlinx.coroutines.delay(UNLINK_RETRY_DELAY_MS)
                        runCatching { getExternalImport().unlink(packageName) }
                            .onSuccess {
                                Logger.i { "External link cleanup retry succeeded for $packageName" }

                                runCatching {
                                    if (shouldRescan(packageName)) {
                                        getExternalImport().runDeltaScan(setOf(packageName))
                                    }
                                }.onFailure { e ->
                                    Logger.w(e) { "Post-retry delta scan failed for $packageName" }
                                }
                            }.onFailure { retryError ->
                                Logger.w(retryError) {
                                    "External link cleanup final failure for $packageName; " +
                                        "row may persist until next periodic scan"
                                }
                            }
                    }
                }
            if (mayDropRow) {
                Logger.i { "Removed uninstalled app via broadcast: $packageName" }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e { "PackageEventReceiver remove error for $packageName: ${e.message}" }
        }
    }

    companion object {
        private const val UNLINK_RETRY_DELAY_MS: Long = 1_000
        private const val EVENT_DEDUP_WINDOW_MS: Long = 1_500L
        private const val MAX_DEDUP_ENTRIES: Int = 128
        private const val DEFAULT_BACKFILL_WAIT_MS: Long = 8_000L

        // The manifest receiver and the dynamically registered one are separate instances in this
        // process, so per-package serialization only holds when the locks are shared here.
        private val eventLocks = ConcurrentHashMap<String, Mutex>()
        private val eventDedupLock = Any()
        private val recentEvents = HashMap<String, Long>()

        private fun lockFor(packageName: String): Mutex = eventLocks.getOrPut(packageName) { Mutex() }

        internal fun clearEventDedupForTests() {
            synchronized(eventDedupLock) { recentEvents.clear() }
        }

        fun createIntentFilter(): IntentFilter =
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
                addAction(Intent.ACTION_MY_PACKAGE_REPLACED)
                addDataScheme("package")
            }
    }
}
