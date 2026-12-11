package zed.rainxch.core.data.services

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import zed.rainxch.core.data.download.AssetSourceGoneException
import zed.rainxch.core.data.download.AssetSourceRefetcher
import zed.rainxch.core.data.download.AutoUpdateForegroundYieldPolicy
import zed.rainxch.core.data.network.BackgroundRequest
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.services.dhizuku.DhizukuServiceManager
import zed.rainxch.core.data.services.dhizuku.model.DhizukuStatus
import zed.rainxch.core.data.services.root.RootServiceManager
import zed.rainxch.core.data.services.root.model.RootStatus
import zed.rainxch.core.data.services.shizuku.ShizukuServiceManager
import zed.rainxch.core.data.services.shizuku.model.ShizukuStatus
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.InstallerType
import zed.rainxch.core.domain.model.installation.stageInstall
import zed.rainxch.core.domain.model.installation.withLatestSnapshot
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.MultiSourceDownloader
import zed.rainxch.core.domain.system.SystemInstallSerializer
import java.io.File

class AutoUpdateWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params),
    KoinComponent {
    private val installedAppsRepository: InstalledAppsRepository by inject()
    private val installer: Installer by inject()
    private val downloader: Downloader by inject()
    private val digestVerifier: DigestVerifier by inject()
    private val tweaksRepository: TweaksRepository by inject()
    private val shizukuServiceManager: ShizukuServiceManager by inject()
    private val dhizukuServiceManager: DhizukuServiceManager by inject()
    private val rootServiceManager: RootServiceManager by inject()
    private val systemInstallSerializer: SystemInstallSerializer by inject()

    override suspend fun doWork(): Result = withContext(BackgroundRequest()) { runAutoUpdate() }

    private suspend fun runAutoUpdate(): Result {
        return try {
            Logger.i { "AutoUpdateWorker: Starting auto-update" }

            val autoUpdateEnabled = tweaksRepository.getAutoUpdateEnabled().first()
            val installerType = tweaksRepository.getInstallerType().first()
            val silentReady = isSilentInstallerReady(installerType)

            if (!autoUpdateEnabled || !silentReady) {
                Logger.i {
                    "AutoUpdateWorker: Conditions not met (autoUpdate=$autoUpdateEnabled, installer=$installerType, silentReady=$silentReady), skipping"
                }
                return Result.success()
            }

            val appsWithUpdates = installedAppsRepository.getAppsWithUpdates().first()
            if (appsWithUpdates.isEmpty()) {
                Logger.d { "AutoUpdateWorker: No apps need updating" }
                return Result.success()
            }

            setForegroundIfAllowed(createForegroundInfo("Updating apps...", 0, appsWithUpdates.size))

            val yieldPolicy =
                AutoUpdateForegroundYieldPolicy(
                    gateway = getKoin().getOrNull<NetworkGateway>(),
                    downloadOrchestrator = getKoin().getOrNull<DownloadOrchestrator>(),
                    reporter = getKoin().getOrNull<DiagnosticReporter>() ?: NoOpDiagnosticReporter,
                )
            val outcome =
                yieldPolicy.runBatch(
                    apps = appsWithUpdates,
                    appNameOf = { it.appName },
                    onBeforeApp = { index, app ->
                        setForegroundIfAllowed(
                            createForegroundInfo(
                                "Updating ${app.appName}...",
                                index + 1,
                                appsWithUpdates.size,
                            ),
                        )
                    },
                    onUpdateApp = { app ->
                        updateApp(app)
                        Logger.i { "AutoUpdateWorker: Successfully updated ${app.appName}" }
                    },
                    onAppFailed = { app, e ->
                        Logger.e { "AutoUpdateWorker: Failed to update ${app.appName}: ${e.message}" }
                        clearPendingSafely(app.packageName)
                    },
                )

            if (outcome.successfulApps.isNotEmpty() || outcome.failedApps.isNotEmpty()) {
                showSummaryNotification(outcome.successfulApps, outcome.failedApps)
            }

            if (outcome.yieldedToForeground) {
                Logger.i {
                    "AutoUpdateWorker: Yielded to foreground work with ${outcome.remainingApps.size} app(s) deferred"
                }
                return Result.retry()
            }

            Logger.i {
                "AutoUpdateWorker: Completed. Success: ${outcome.successfulApps.size}, " +
                    "Failed: ${outcome.failedApps.size}"
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e { "AutoUpdateWorker: Fatal error: ${e.message}" }
            if (runAttemptCount < 2) {
                Result.retry()
            } else {
                Result.failure()
            }
        }
    }

    private fun isSilentInstallerReady(installerType: InstallerType): Boolean =
        when (installerType) {
            InstallerType.SHIZUKU -> {
                shizukuServiceManager.refreshStatus()
                shizukuServiceManager.status.value == ShizukuStatus.READY
            }

            InstallerType.DHIZUKU -> {
                dhizukuServiceManager.refreshStatus()
                dhizukuServiceManager.status.value == DhizukuStatus.READY
            }

            InstallerType.ROOT -> {
                rootServiceManager.refreshStatus()
                rootServiceManager.status.value == RootStatus.READY
            }

            InstallerType.THIRD_PARTY, InstallerType.DEFAULT -> {
                false
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun clearPendingSafely(packageName: String) {
        try {
            installedAppsRepository.updatePendingStatus(packageName, false)
        } catch (e: CancellationException) {
            throw e
        } catch (clearEx: Exception) {
            Logger.e { "AutoUpdateWorker: Failed to clear pending status: ${clearEx.message}" }
        }
    }

    private suspend fun updateApp(app: InstalledApp) {
        val assetUrl =
            app.latestAssetUrl
                ?: throw IllegalStateException("No asset URL for ${app.appName}")
        val assetName =
            app.latestAssetName
                ?: throw IllegalStateException("No asset name for ${app.appName}")
        val latestVersion =
            app.latestVersion
                ?: throw IllegalStateException("No latest version for ${app.appName}")

        val ext = assetName.substringAfterLast('.', "").lowercase()

        val existingPath = downloader.getDownloadedFilePath(assetName)
        if (existingPath != null) {
            val file = java.io.File(existingPath)
            try {
                val apkInfo = installer.getApkInfoExtractor().extractPackageInfo(existingPath)
                val normalizedExisting =
                    apkInfo?.versionName?.removePrefix("v")?.removePrefix("V") ?: ""
                val normalizedLatest = latestVersion.removePrefix("v").removePrefix("V")
                if (normalizedExisting != normalizedLatest) {
                    file.delete()
                    Logger.d { "AutoUpdateWorker: Deleted mismatched existing file for ${app.appName}" }
                }
            } catch (_: Exception) {
                file.delete()
                Logger.d { "AutoUpdateWorker: Deleted unextractable existing file for ${app.appName}" }
            }
        }

        val initialAsset =
            ResolvedAutoUpdateAsset(
                url = assetUrl,
                name = assetName,
                version = latestVersion,
                identity =
                    AssetIdentity(
                        assetId = app.latestAssetId ?: 0L,
                        digest = app.latestAssetDigest,
                        size = app.latestAssetSize ?: -1L,
                    ),
            )
        Logger.d { "AutoUpdateWorker: Downloading $assetName for ${app.appName}" }
        val downloaded = downloadWithRefetch(app, initialAsset)

        val initialFilePath =
            downloader.getDownloadedFilePath(downloaded.asset.name)
                ?: throw IllegalStateException("Downloaded file not found for ${app.appName}")

        val filePath =
            AutoUpdateForegroundYieldPolicy.verifyDigestOrDirectRefetch(
                appName = app.appName,
                filePath = initialFilePath,
                expectedDigest = downloaded.asset.identity.digest,
                usedMirror = downloaded.usedMirror,
                digestVerifier = digestVerifier,
                deleteFile = { path -> File(path).delete() },
                directRefetch = {
                    downloader
                        .download(
                            downloaded.asset.url,
                            downloaded.asset.name,
                            bypassMirror = true,
                            identity = downloaded.asset.identity,
                        ).collect { }
                    downloader.getDownloadedFilePath(downloaded.asset.name)
                },
            )

        val apkInfo =
            installer.getApkInfoExtractor().extractPackageInfo(filePath)

        if (apkInfo != null && apkInfo.packageName != app.packageName) {
            Logger.e {
                "AutoUpdateWorker: Package name mismatch for ${app.appName}! " +
                    "Expected: ${app.packageName}, got: ${apkInfo.packageName}. " +
                    "Skipping auto-update."
            }
            throw IllegalStateException(
                "Package name mismatch for ${app.appName}: expected ${app.packageName}, got ${apkInfo.packageName}",
            )
        }

        val currentApp = installedAppsRepository.getAppByPackage(app.packageName)

        if (apkInfo != null && currentApp?.signingFingerprint != null) {
            val expected = currentApp.signingFingerprint!!.trim().uppercase()
            val actual = apkInfo.signingFingerprint?.trim()?.uppercase()
            if (actual == null || expected != actual) {
                Logger.e {
                    "AutoUpdateWorker: Signing key mismatch for ${app.appName}! " +
                        "Expected: ${currentApp.signingFingerprint}, got: ${apkInfo.signingFingerprint}. " +
                        "Skipping auto-update."
                }
                throw IllegalStateException(
                    "Signing fingerprint verification failed for ${app.appName}, blocking auto-update",
                )
            }
        }

        if (apkInfo == null) {
            Logger.w { "AutoUpdateWorker: APK info extraction failed for ${app.appName}, installing without validation" }
        }

        if (currentApp != null) {
            installedAppsRepository.updateApp(
                currentApp
                    .stageInstall(
                        releaseId = currentApp.latestReleaseId,
                        assetId = currentApp.latestAssetId,
                        assetDigest = currentApp.latestAssetDigest,
                        releasePublishedAt = currentApp.latestReleasePublishedAt,
                        startedAt = System.currentTimeMillis(),
                        pendingInstallVersionCode = apkInfo?.versionCode,
                    ).withLatestSnapshot(
                        version = latestVersion,
                        assetName = assetName,
                        assetUrl = assetUrl,
                        versionName = apkInfo?.versionName ?: latestVersion,
                        versionCode = apkInfo?.versionCode ?: 0L,
                    ),
            )
        }

        val installerLabel = tweaksRepository.getInstallerType().first().name
        Logger.d { "AutoUpdateWorker: Installing ${app.appName} via $installerLabel" }
        try {
            systemInstallSerializer.awaitFreeAndMarkPending(app.packageName)
            installer.install(filePath, ext)
        } catch (e: CancellationException) {
            systemInstallSerializer.markCompleted(app.packageName)
            throw e
        } catch (e: Exception) {
            systemInstallSerializer.markCompleted(app.packageName)
            installedAppsRepository.updatePendingStatus(app.packageName, false)
            throw e
        }

        Logger.d { "AutoUpdateWorker: Install command completed for ${app.appName}, waiting for system confirmation via broadcast" }
    }

    private suspend fun downloadWithRefetch(
        app: InstalledApp,
        initial: ResolvedAutoUpdateAsset,
    ): DownloadedAutoUpdateAsset {
        val multiSource = getKoin().getOrNull<MultiSourceDownloader>()
        val mirrorActive =
            multiSource != null &&
                ProxyManager.currentMirror()?.let { TrafficKind.RELEASE_ASSET in it.trafficKinds } == true
        return try {
            fetchAssetBytes(multiSource, initial)
            DownloadedAutoUpdateAsset(asset = initial, usedMirror = mirrorActive)
        } catch (e: CancellationException) {
            throw e
        } catch (gone: AssetSourceGoneException) {
            val refetched = refetchGoneAsset(app, initial) ?: throw gone
            fetchAssetBytes(multiSource, refetched)
            DownloadedAutoUpdateAsset(asset = refetched, usedMirror = mirrorActive)
        }
    }

    private suspend fun fetchAssetBytes(
        multiSource: MultiSourceDownloader?,
        asset: ResolvedAutoUpdateAsset,
    ) {
        if (multiSource != null) {
            multiSource.download(asset.url, asset.name, identity = asset.identity).collect { }
        } else {
            downloader.download(asset.url, asset.name, identity = asset.identity).collect { }
        }
    }

    private suspend fun refetchGoneAsset(
        app: InstalledApp,
        initial: ResolvedAutoUpdateAsset,
    ): ResolvedAutoUpdateAsset? {
        val refetcher = getKoin().getOrNull<AssetSourceRefetcher>()
        val refreshed =
            refetcher?.refetch(
                DownloadSpec(
                    packageName = app.packageName,
                    repoOwner = app.repoOwner,
                    repoName = app.repoName,
                    repoId = app.repoId,
                    sourceHost = app.sourceHost,
                    asset =
                        GithubAsset(
                            id = initial.identity.assetId,
                            name = initial.name,
                            contentType = "",
                            size = initial.identity.size,
                            downloadUrl = initial.url,
                            digest = initial.identity.digest,
                        ),
                    displayAppName = app.appName,
                    installPolicy = InstallPolicy.AlwaysInstall,
                    releaseTag = initial.version,
                    releaseId = app.latestReleaseId,
                ),
            )
        return refreshed?.let { spec ->
            ResolvedAutoUpdateAsset(
                url = spec.asset.downloadUrl,
                name = initial.name,
                version = spec.releaseTag,
                identity =
                    AssetIdentity(
                        assetId = spec.asset.id,
                        digest = spec.asset.digest,
                        size = spec.asset.size,
                    ),
            )
        }
    }

    private data class ResolvedAutoUpdateAsset(
        val url: String,
        val name: String,
        val version: String,
        val identity: AssetIdentity,
    )

    private data class DownloadedAutoUpdateAsset(
        val asset: ResolvedAutoUpdateAsset,
        val usedMirror: Boolean,
    )

    private fun createForegroundInfo(
        message: String,
        current: Int,
        total: Int,
    ): ForegroundInfo {
        val builder =
            NotificationCompat
                .Builder(applicationContext, UPDATE_SERVICE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Komi Store")
                .setContentText(message)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .setSilent(true)

        if (total > 0) {
            builder.setProgress(total, current, false)
        }

        val notification = builder.build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ForegroundInfo(
                FOREGROUND_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(FOREGROUND_NOTIFICATION_ID, notification)
        }
    }

    @SuppressLint("MissingPermission")
    private fun showSummaryNotification(
        successfulApps: List<String>,
        failedApps: List<String>,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted =
                ContextCompat.checkSelfPermission(
                    applicationContext,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        if (successfulApps.isEmpty() && failedApps.isEmpty()) return

        val title =
            when {
                failedApps.isEmpty() -> "${successfulApps.size} app${if (successfulApps.size > 1) "s" else ""} updated"
                successfulApps.isEmpty() -> "Failed to update ${failedApps.size} app${if (failedApps.size > 1) "s" else ""}"
                else -> "${successfulApps.size} updated, ${failedApps.size} failed"
            }

        val text =
            when {
                failedApps.isEmpty() -> successfulApps.joinToString(", ")

                successfulApps.isEmpty() -> failedApps.joinToString(", ")

                else -> "Updated: ${successfulApps.joinToString(", ")}. Failed: ${
                    failedApps.joinToString(
                        ", ",
                    )
                }"
            }

        val launchIntent =
            applicationContext.packageManager
                .getLaunchIntentForPackage(applicationContext.packageName)
                ?.apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }

        val pendingIntent =
            launchIntent?.let {
                PendingIntent.getActivity(
                    applicationContext,
                    0,
                    it,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }

        val notification =
            NotificationCompat
                .Builder(applicationContext, UPDATES_CHANNEL_ID)
                .setSmallIcon(
                    if (failedApps.isEmpty()) {
                        android.R.drawable.stat_sys_download_done
                    } else {
                        android.R.drawable.stat_notify_error
                    },
                ).setContentTitle(title)
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()

        NotificationManagerCompat
            .from(applicationContext)
            .notify(SUMMARY_NOTIFICATION_ID, notification)
    }

    companion object {
        const val WORK_NAME = "github_store_auto_update"
        private const val UPDATES_CHANNEL_ID = "app_updates"
        private const val UPDATE_SERVICE_CHANNEL_ID = "update_service"
        private const val FOREGROUND_NOTIFICATION_ID = 1004
        private const val SUMMARY_NOTIFICATION_ID = 1005
    }
}
