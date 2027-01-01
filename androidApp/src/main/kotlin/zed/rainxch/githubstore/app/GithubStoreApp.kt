package zed.rainxch.githubstore.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.core.content.ContextCompat
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.get
import org.koin.android.ext.android.inject
import org.koin.android.ext.koin.androidContext
import zed.rainxch.core.data.local.db.dao.ExternalLinkDao
import zed.rainxch.core.data.network.BackgroundRequest
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.services.AndroidInstaller
import zed.rainxch.core.data.services.CrashLogs
import zed.rainxch.core.data.services.DownloadNotificationObserver
import zed.rainxch.core.data.services.PackageEventReceiver
import zed.rainxch.core.data.services.UpdateScheduler
import zed.rainxch.core.domain.diagnostics.DiagnosticCapacity
import zed.rainxch.core.domain.diagnostics.DiagnosticManagement
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.installation.PendingInstallResolution
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.installation.normalizeInstalledTag
import zed.rainxch.core.domain.model.installation.parkedBytesMatch
import zed.rainxch.core.domain.model.installation.pendingInstallResolution
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.ProxyRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.repository.settlePendingInstall
import zed.rainxch.core.domain.system.DatabaseRecoverySource
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.githubstore.app.di.initKoin
import zed.rainxch.githubstore.app.diagnostics.DiagnosticSession
import zed.rainxch.githubstore.app.diagnostics.diagnosticSessionModule

class GithubStoreApp : Application() {
    private var packageEventReceiver: PackageEventReceiver? = null
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val proxyRepository: ProxyRepository by inject()
    private val logger: KomiStoreLogger by inject()

    override fun onCreate() {
        super.onCreate()
        CrashLogs.install(this)

        DiagnosticSession.install(this)

        initKoin {
            androidContext(this@GithubStoreApp)
            modules(diagnosticSessionModule)
        }

        appScope.launch {
            runCatching {
                val capacity =
                    DiagnosticCapacity.fromMebibytes(
                        get<TweaksRepository>().getDiagnosticCapacityMiB().first(),
                    ) ?: DiagnosticCapacity.DEFAULT
                get<DiagnosticManagement>().setRetentionCapacity(capacity)
            }.onFailure {
                logger.warn("$it - Diagnostic capacity restore failed")
            }
        }

        appScope.launch {
            runCatching {
                createNotificationChannels()
            }.onFailure {
                logger.warn("$it - Notification-channel creation failed")
            }
        }

        appScope.launch {
            runCatching {
                registerPackageEventReceiver()
            }.onFailure {
                logger.warn("$it - Dynamic PackageEventReceiver registration failed")
            }
        }

        appScope.launch {
            runCatching {
                startDownloadNotificationObserver()
            }.onFailure {
                logger.warn("$it - Download notification observer start failed")
            }
        }

        scheduleBackgroundUpdateChecks()
        registerSelfAsInstalledApp()
        scheduleInitialExternalScan()
        scheduleSigningSeedSync()
        scheduleOrphanedSessionCleanup()
        bootstrapProxy()
    }

    @Suppress("TooGenericExceptionCaught")
    private fun scheduleOrphanedSessionCleanup() {
        appScope.launch {
            try {
                val pendingPackages =
                    get<InstalledAppsRepository>()
                        .getAllInstalledApps()
                        .first()
                        .filter { it.isPendingInstall }
                        .map { it.packageName }
                        .toSet()
                if (get<DatabaseRecoverySource>().isTemporarySession) return@launch
                AndroidInstaller.cleanupOrphanedSessions(
                    context = this@GithubStoreApp,
                    pendingPackages = pendingPackages,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("$e - Orphaned PackageInstaller session cleanup failed")
            }
        }
    }

    private fun bootstrapProxy() {
        runCatching {
            ProxyManager.bootstrap(
                repository = proxyRepository,
                appScope = appScope,
            )
        }.onFailure {
            logger.warn("$it - Proxy bootstrap failed")
        }
    }

    private fun scheduleInitialExternalScan() {
        appScope.launch {
            runCatching {
                get<ExternalImportRepository>().scheduleInitialScanIfNeeded()
            }.onFailure {
                logger.warn("$it - Initial external scan scheduling failed")
            }
        }
    }

    private fun scheduleSigningSeedSync() {
        appScope.launch(BackgroundRequest()) {
            runCatching {
                get<ExternalImportRepository>().syncSigningFingerprintSeed()
            }.onFailure {
                logger.warn("$it - Signing seed sync failed")
            }
        }
    }

    private fun startDownloadNotificationObserver() {
        get<DownloadNotificationObserver>().start(get<CoroutineScope>())
    }

    private fun createNotificationChannels() {
        val notificationManager = getSystemService(NotificationManager::class.java)

        val updatesChannel =
            NotificationChannel(
                UPDATES_CHANNEL_ID,
                "App Updates",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Notifications when app updates are available"
            }
        notificationManager.createNotificationChannel(updatesChannel)

        val serviceChannel =
            NotificationChannel(
                UPDATE_SERVICE_CHANNEL_ID,
                "Update Service",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Background update check and auto-update progress"
                setShowBadge(false)
            }
        notificationManager.createNotificationChannel(serviceChannel)

        val downloadsChannel =
            NotificationChannel(
                DOWNLOADS_CHANNEL_ID,
                "Downloads",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Live progress for in-flight downloads"
                setShowBadge(false)
            }
        notificationManager.createNotificationChannel(downloadsChannel)
    }

    private fun registerPackageEventReceiver() {
        val receiver =
            PackageEventReceiver(
                installedAppsRepository = get<InstalledAppsRepository>(),
                packageMonitor = get<PackageMonitor>(),
                externalImportRepository = get<ExternalImportRepository>(),
                externalLinkDao = get<ExternalLinkDao>(),
                appScope = get<CoroutineScope>(),
                systemInstallSerializer = get<SystemInstallSerializer>(),
                tweaksRepository = get<TweaksRepository>(),
            )
        val filter = PackageEventReceiver.createIntentFilter()

        ContextCompat.registerReceiver(
            this,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        packageEventReceiver = receiver
    }

    private fun scheduleBackgroundUpdateChecks() {
        appScope.launch {
            try {
                val tweaks = get<TweaksRepository>()
                val enabled = tweaks.getUpdateCheckEnabled().first()
                if (!enabled) {
                    UpdateScheduler.cancel(this@GithubStoreApp)
                    Logger.i { "Background update check disabled — skipping schedule" }
                    return@launch
                }
                val intervalHours = tweaks.getUpdateCheckInterval().first()
                UpdateScheduler.schedule(
                    context = this@GithubStoreApp,
                    intervalHours = intervalHours,
                )
            } catch (e: Exception) {
                Logger.e(e) { "Failed to schedule background update checks" }
            }
        }
    }

    private fun registerSelfAsInstalledApp() {
        appScope.launch {
            try {
                val repo = get<InstalledAppsRepository>()
                val selfPackageName = packageName
                val existing = repo.getAppByPackage(selfPackageName)

                if (existing != null) {
                    if (existing.isPendingInstall) {
                        resolveSelfPendingInstall(existing, repo)
                    } else {
                        normalizeSelfInstalledVersion(existing, repo)
                    }
                    return@launch
                }

                val packageMonitor = get<PackageMonitor>()
                val systemInfo = packageMonitor.getInstalledPackageInfo(selfPackageName)
                if (systemInfo == null) {
                    logger.warn("GithubStoreApp: Skip self-registration, package info missing for $selfPackageName")
                    return@launch
                }

                val now = System.currentTimeMillis()
                val versionName = systemInfo.versionName
                val versionCode = systemInfo.versionCode

                val selfApp =
                    InstalledApp(
                        packageName = selfPackageName,
                        repoId = SELF_REPO_ID,
                        repoName = SELF_REPO_NAME,
                        repoOwner = SELF_REPO_OWNER,
                        repoOwnerAvatarUrl = SELF_AVATAR_URL,
                        repoDescription = "A cross-platform app store for GitHub releases",
                        primaryLanguage = "Kotlin",
                        repoUrl = "https://github.com/$SELF_REPO_OWNER/$SELF_REPO_NAME",
                        installedVersion = versionName,
                        installedAssetName = null,
                        installedAssetUrl = null,
                        latestVersion = null,
                        latestAssetName = null,
                        latestAssetUrl = null,
                        latestAssetSize = null,
                        appName = "Komi Store",
                        installSource = InstallSource.THIS_APP,
                        installedAt = now,
                        lastCheckedAt = 0L,
                        lastUpdatedAt = now,
                        isUpdateAvailable = false,
                        updateCheckEnabled = true,
                        releaseNotes = null,
                        systemArchitecture = "",
                        fileExtension = "apk",
                        isPendingInstall = false,
                        installedVersionName = versionName,
                        installedVersionCode = versionCode,
                        signingFingerprint = SELF_SHA256_FINGERPRINT,
                        boundAt = systemInfo.lastUpdateTime,
                    )

                repo.saveInstalledApp(selfApp)
                Logger.i("Komi Store App: App added")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(e) { "Komi Store App: Failed to register self as installed app" }
            }
        }
    }

    private suspend fun normalizeSelfInstalledVersion(
        existing: InstalledApp,
        repo: InstalledAppsRepository,
    ) {
        val latestTag = existing.latestVersion ?: return
        if (existing.installedVersion == latestTag) return
        try {
            val packageMonitor = get<PackageMonitor>()
            val systemInfo = packageMonitor.getInstalledPackageInfo(packageName) ?: return
            if (systemInfo.versionCode != existing.installedVersionCode ||
                existing.latestVersionCode != systemInfo.versionCode
            ) {
                return
            }
            repo.updateApp(
                existing.normalizeInstalledTag(
                    tag = latestTag,
                    isUpdateAvailable = existing.isUpdateAvailable,
                ),
            )
            Logger.i { "Normalized stale self installedVersion tag to $latestTag" }
        } catch (e: Exception) {
            Logger.w(e) { "Failed to normalize self installedVersion tag" }
        }
    }

    private suspend fun resolveSelfPendingInstall(
        existing: InstalledApp,
        repo: InstalledAppsRepository,
    ) {
        try {
            val packageMonitor = get<PackageMonitor>()
            val systemInfo = packageMonitor.getInstalledPackageInfo(packageName)
            val initialResolution = existing.pendingInstallResolution(systemInfo)
            val resolution =
                if (initialResolution is PendingInstallResolution.Keep &&
                    systemInfo != null &&
                    selfApkMatchesParkedBytes(existing, systemInfo)
                ) {
                    PendingInstallResolution.Reached(
                        resolvedTag =
                            existing.pendingInstallVersion
                                ?: existing.latestVersion
                                ?: systemInfo.versionName,
                        versionName = systemInfo.versionName,
                        versionCode = systemInfo.versionCode,
                        installedAt = systemInfo.lastUpdateTime,
                    )
                } else {
                    initialResolution
                }
            when (resolution) {
                PendingInstallResolution.Keep -> {
                    Logger.i { "Kept parked self-update (target not proven)" }
                }

                is PendingInstallResolution.Reached -> {
                    repo.settlePendingInstall(
                        packageName = packageName,
                        reached = resolution,
                        at = systemInfo?.lastUpdateTime ?: System.currentTimeMillis(),
                    )
                    try {
                        val disposal =
                            repo.discardParkedInstall(packageName, existing.pendingInstallFilePath)
                        if (disposal == ParkedInstallDisposal.Discarded) {
                            Logger.i {
                                "Resolved self-update pending install: ${resolution.versionName} " +
                                    "(code=${resolution.versionCode}, tag=${resolution.resolvedTag})"
                            }
                        } else {
                            Logger.w { "Parked self-update is not gone yet; the next sync will retry" }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logger.e(e) { "Parked self-update not discarded; the next sync will retry" }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "Failed to resolve self-update pending install" }
        }
    }

    @Suppress("ReturnCount")
    private suspend fun selfApkMatchesParkedBytes(
        existing: InstalledApp,
        systemInfo: SystemPackageInfo,
    ): Boolean {
        val apkPath = systemInfo.apkPath?.takeIf { it.isNotBlank() } ?: return false
        val targetCode = existing.pendingInstallVersionCode
        if (targetCode != null && systemInfo.versionCode != targetCode) return false
        val parkedPath = existing.pendingInstallFilePath?.takeIf { it.isNotBlank() }
        if (existing.pendingInstallAssetDigest == null && parkedPath == null) return false
        return withContext(Dispatchers.IO) {
            val verifier = get<DigestVerifier>()
            val installedHash = computeSelfSha256OrNull(verifier, apkPath)
            val parkedFileHash =
                if (existing.pendingInstallAssetDigest == null && parkedPath != null) {
                    computeSelfSha256OrNull(verifier, parkedPath)
                } else {
                    null
                }
            parkedBytesMatch(
                installedHash = installedHash,
                parkedDigest = existing.pendingInstallAssetDigest,
                parkedFileHash = parkedFileHash,
                releaseDigest = null,
            )
        }
    }

    private suspend fun computeSelfSha256OrNull(
        verifier: DigestVerifier,
        path: String,
    ): String? =
        try {
            verifier.computeSha256(path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    companion object {
        private const val SELF_REPO_ID = 1101281251L
        private const val SELF_SHA256_FINGERPRINT =
            @Suppress("ktlint:standard:max-line-length")
            "B7:F2:8E:19:8E:48:C1:93:B0:38:C6:5D:92:DD:F7:BC:07:7B:0D:B5:9E:BC:9B:25:0A:6D:AC:48:C1:18:03:CA"
        private const val SELF_REPO_OWNER = "komi-store"
        private const val SELF_REPO_NAME = "komi-store"
        private const val SELF_AVATAR_URL =
            @Suppress("ktlint:standard:max-line-length")
            "https://raw.githubusercontent.com/komi-store/komi-store/refs/heads/main/media-resources/app_icon.png"
        const val UPDATES_CHANNEL_ID = "app_updates"
        const val UPDATE_SERVICE_CHANNEL_ID = "update_service"
        const val DOWNLOADS_CHANNEL_ID = "app_downloads"
    }
}
