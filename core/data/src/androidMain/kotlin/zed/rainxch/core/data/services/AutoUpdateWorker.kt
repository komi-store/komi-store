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
import androidx.core.app.PendingIntentCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import zed.rainxch.core.data.download.AssetRefetchOutcome
import zed.rainxch.core.data.download.AssetSourceGoneException
import zed.rainxch.core.data.download.AssetSourceRefetcher
import zed.rainxch.core.data.download.AutoUpdateForegroundYieldPolicy
import zed.rainxch.core.data.network.BackgroundRequest
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.services.dhizuku.DhizukuServiceManager
import zed.rainxch.core.data.services.root.RootServiceManager
import zed.rainxch.core.data.services.shizuku.ShizukuServiceManager
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.installation.ApkInstallDecision
import zed.rainxch.core.domain.model.installation.ApkInstallGate
import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.model.installation.DownloadedArtifact
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.InstallerType
import zed.rainxch.core.domain.model.installation.hasActualUpdate
import zed.rainxch.core.domain.model.installation.stageDownloadedArtifact
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.MultiSourceDownloader
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.update.UpdateAdvisory
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import zed.rainxch.core.domain.utils.AssetFileName
import java.io.File

@Suppress("TooManyFunctions")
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

    override suspend fun doWork(): Result =
        withContext(BackgroundRequest()) {
            try {
                runAutoUpdate()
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

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    private suspend fun runAutoUpdate(): Result {
        return try {
            Logger.i { "AutoUpdateWorker: Starting auto-update" }
            val diagnostics = diagnosticReporter()

            val autoUpdateEnabled = tweaksRepository.getAutoUpdateEnabled().first()
            val installerType = tweaksRepository.getInstallerType().first()
            val silentBackend =
                installerType == InstallerType.SHIZUKU ||
                    installerType == InstallerType.DHIZUKU ||
                    installerType == InstallerType.ROOT
            val silentReady = if (silentBackend) isSilentInstallerReady(installerType) else false

            if (autoUpdateEnabled) {
                getKoin().getOrNull<SyncInstalledAppsUseCase>()?.invoke()?.onFailure {
                    Logger.w { "AutoUpdateWorker: pre-run sync failed: ${it.message}" }
                }
            }
            val appsWithUpdates =
                installedAppsRepository
                    .getAppsWithUpdates()
                    .first()
                    .filter { it.hasActualUpdate() }

            if (!autoUpdateEnabled || !silentReady) {
                if (autoUpdateEnabled && silentBackend && appsWithUpdates.isNotEmpty()) {
                    val shown =
                        UpdateNotificationHelper.showUpdatesAvailable(
                            context = applicationContext,
                            appsWithUpdates = appsWithUpdates,
                            tag = "AutoUpdateWorker",
                        )
                    diagnostics.report(
                        SchedulingFallbackEvent(
                            fallbackKind = "SilentBackendFallbackNotify",
                            severity = DiagnosticSeverity.WARN,
                            outcome = "notification",
                            stage = "auto-update-worker",
                            detailCode = "silentBackendUnavailable",
                            extraData =
                                mapOf(
                                    "installerType" to installerType.name,
                                    "appsCount" to appsWithUpdates.size.toString(),
                                    "notificationId" to
                                        UpdateNotificationHelper.NOTIFICATION_ID.toString(),
                                    "notified" to shown.toString(),
                                ),
                        ),
                    )
                }
                Logger.i {
                    "AutoUpdateWorker: Conditions not met (autoUpdate=$autoUpdateEnabled, installer=$installerType, silentReady=$silentReady), skipping"
                }
                return Result.success()
            }

            if (appsWithUpdates.isEmpty()) {
                Logger.d { "AutoUpdateWorker: No apps need updating" }
                return Result.success()
            }

            setForegroundIfAllowed(createForegroundInfo("Updating apps...", 0, appsWithUpdates.size))

            val yieldPolicy =
                AutoUpdateForegroundYieldPolicy(
                    gateway = getKoin().getOrNull<NetworkGateway>(),
                    downloadOrchestrator = getKoin().getOrNull<DownloadOrchestrator>(),
                    reporter = diagnostics,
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

    private suspend fun isSilentInstallerReady(installerType: InstallerType): Boolean =
        when (installerType) {
            InstallerType.SHIZUKU -> {
                shizukuServiceManager.awaitReady(SILENT_READY_WAIT_MS)
            }

            InstallerType.DHIZUKU -> {
                dhizukuServiceManager.awaitReady(SILENT_READY_WAIT_MS)
            }

            InstallerType.ROOT -> {
                rootServiceManager.awaitReady(SILENT_READY_WAIT_MS)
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
        val scopedAssetName = AssetFileName.scoped(app.repoOwner, app.repoName, assetName)

        val ext = assetName.substringAfterLast('.', "").lowercase()

        val initialAsset =
            ResolvedAutoUpdateAsset(
                url = assetUrl,
                name = assetName,
                downloadName = scopedAssetName,
                version = latestVersion,
                releaseId = app.latestReleaseId,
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
            downloader.getDownloadedFilePath(downloaded.asset.downloadName)
                ?: throw IllegalStateException("Downloaded file not found for ${app.appName}")

        val verified =
            AutoUpdateForegroundYieldPolicy.verifyDigestWithSourceRefetch(
                appName = app.appName,
                filePath = initialFilePath,
                expectedDigest = downloaded.asset.identity.digest,
                usedMirror = downloaded.usedMirror,
                digestVerifier = digestVerifier,
                deleteFile = { path -> File(path).delete() },
                refetchOutcome = {
                    val refetcher = getKoin().getOrNull<AssetSourceRefetcher>()
                    refetcher?.refetchOutcome(toDownloadSpec(app, downloaded.asset))
                        ?: AssetRefetchOutcome.Unchanged
                },
                directRefetch = { movedSpec ->
                    val target =
                        movedSpec?.let { spec -> toResolvedAutoUpdateAsset(spec, downloaded.asset.downloadName) }
                            ?: downloaded.asset
                    downloader
                        .download(
                            target.url,
                            target.downloadName,
                            bypassMirror = true,
                            identity = target.identity,
                        ).collect { }
                    downloader.getDownloadedFilePath(target.downloadName)
                },
            )
        val filePath = verified.filePath
        val verifiedAsset =
            verified.refreshedSpec?.let { spec -> toResolvedAutoUpdateAsset(spec, downloaded.asset.downloadName) }
                ?: downloaded.asset
        val finalDigest =
            ArtifactDigest.canonical(verifiedAsset.identity.digest)
                ?: ArtifactDigest.canonical(digestVerifier.computeSha256(filePath))
        val finalAsset = verifiedAsset.copy(identity = verifiedAsset.identity.copy(digest = finalDigest))

        val apkInfo =
            installer.getApkInfoExtractor().extractPackageInfo(filePath)
        val currentApp = installedAppsRepository.getAppByPackage(app.packageName)

        when (
            val gateDecision =
                ApkInstallGate.evaluate(
                    expectedPackageName = app.packageName,
                    existingTarget = currentApp,
                    apkInfo = apkInfo,
                    allowDowngrade = false,
                    allowSignerOverride = false,
                )
        ) {
            ApkInstallDecision.Proceed -> {
                if (apkInfo == null) {
                    Logger.w { "AutoUpdateWorker: APK info extraction failed for ${app.appName}, installing without validation" }
                }
            }

            is ApkInstallDecision.PackageMismatch -> {
                Logger.e {
                    "AutoUpdateWorker: Package name mismatch for ${app.appName}! " +
                        "Expected: ${gateDecision.expectedPackageName}, got: ${gateDecision.actualPackageName}. " +
                        "Skipping auto-update."
                }
                File(filePath).delete()
                error(
                    "Package name mismatch for ${app.appName}: " +
                        "expected ${gateDecision.expectedPackageName}, got ${gateDecision.actualPackageName}",
                )
            }

            is ApkInstallDecision.SignerConflict -> {
                Logger.e {
                    "AutoUpdateWorker: Signing key mismatch for ${app.appName}! " +
                        "Expected: ${gateDecision.expectedFingerprint}, got: ${gateDecision.actualFingerprint}. " +
                        "Skipping auto-update."
                }
                File(filePath).delete()
                error("Signing fingerprint verification failed for ${app.appName}, blocking auto-update")
            }

            is ApkInstallDecision.VersionCodeDowngrade -> {
                Logger.w {
                    "AutoUpdateWorker: Blocking downgrade for ${app.appName}: " +
                        "downloaded versionCode=${gateDecision.candidateVersionCode} < " +
                        "installed=${gateDecision.installedVersionCode}"
                }
                File(filePath).delete()
                if (currentApp != null) {
                    installedAppsRepository.updateApp(
                        currentApp.copy(
                            isUpdateAvailable = false,
                            advisory = UpdateAdvisory.DOWNGRADE_REQUIRED,
                        ),
                    )
                }
                return
            }
        }

        val releasePublishedAt =
            currentApp?.latestReleasePublishedAt?.takeIf {
                currentApp.latestReleaseId == finalAsset.releaseId
            }
        val resolvedAssetId = finalAsset.identity.assetId.takeIf { it > 0L }
        installedAppsRepository.stageInstall(
            packageName = app.packageName,
            path = filePath,
            version = finalAsset.version,
            assetName = finalAsset.name,
            releaseId = finalAsset.releaseId,
            assetId = resolvedAssetId,
            releasePublishedAt = releasePublishedAt,
            assetDigest = finalAsset.identity.digest,
            versionCode = apkInfo?.versionCode,
        )
        val staged = installedAppsRepository.getAppByPackage(app.packageName) ?: currentApp
        if (staged != null) {
            installedAppsRepository.updateApp(
                staged.stageDownloadedArtifact(
                    DownloadedArtifact(
                        filePath = filePath,
                        releaseTag = finalAsset.version,
                        releaseId = finalAsset.releaseId,
                        assetId = resolvedAssetId,
                        assetName = finalAsset.name,
                        assetUrl = finalAsset.url,
                        assetSize = finalAsset.identity.size.takeIf { it >= 0L },
                        assetDigest = finalAsset.identity.digest,
                        releasePublishedAt = releasePublishedAt,
                        versionName = apkInfo?.versionName ?: finalAsset.version,
                        versionCode = apkInfo?.versionCode,
                        startedAt = System.currentTimeMillis(),
                    ),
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
        if (multiSource != null) {
            ProxyManager.awaitRoutePlanReady()
        }
        val mirrorActive =
            multiSource != null &&
                ProxyManager.hasActiveMirrorRoute(TrafficKind.RELEASE_ASSET)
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
            multiSource.download(asset.url, asset.downloadName, identity = asset.identity).collect { }
        } else {
            downloader.download(asset.url, asset.downloadName, identity = asset.identity).collect { }
        }
    }

    private suspend fun refetchGoneAsset(
        app: InstalledApp,
        initial: ResolvedAutoUpdateAsset,
    ): ResolvedAutoUpdateAsset? {
        val refetcher = getKoin().getOrNull<AssetSourceRefetcher>()
        val refreshed = refetcher?.refetch(toDownloadSpec(app, initial))
        return refreshed?.let { spec -> toResolvedAutoUpdateAsset(spec, initial.downloadName) }
    }

    private fun toDownloadSpec(
        app: InstalledApp,
        asset: ResolvedAutoUpdateAsset,
    ): DownloadSpec =
        DownloadSpec(
            packageName = app.packageName,
            repoOwner = app.repoOwner,
            repoName = app.repoName,
            repoId = app.repoId,
            sourceHost = app.sourceHost,
            asset =
                GithubAsset(
                    id = asset.identity.assetId,
                    name = asset.name,
                    contentType = "",
                    size = asset.identity.size,
                    downloadUrl = asset.url,
                    digest = asset.identity.digest,
                ),
            displayAppName = app.appName,
            installPolicy = InstallPolicy.AlwaysInstall,
            releaseTag = asset.version,
            releaseId = asset.releaseId ?: app.latestReleaseId,
        )

    private fun toResolvedAutoUpdateAsset(
        spec: DownloadSpec,
        downloadName: String,
    ): ResolvedAutoUpdateAsset =
        ResolvedAutoUpdateAsset(
            url = spec.asset.downloadUrl,
            name = spec.asset.name,
            downloadName = downloadName,
            version = spec.releaseTag,
            releaseId = spec.releaseId,
            identity =
                AssetIdentity(
                    assetId = spec.asset.id,
                    digest = spec.asset.digest,
                    size = spec.asset.size,
                ),
        )

    private data class ResolvedAutoUpdateAsset(
        val url: String,
        val name: String,
        val downloadName: String,
        val version: String,
        val releaseId: Long?,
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
                PendingIntentCompat.getActivity(
                    applicationContext,
                    0,
                    it,
                    PendingIntent.FLAG_UPDATE_CURRENT,
                    false,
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
        private const val SILENT_READY_WAIT_MS = 5_000L
    }
}
