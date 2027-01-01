package zed.rainxch.core.data.services

import android.content.Context
import android.net.ConnectivityManager
import co.touchlab.kermit.Logger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.installation.ApkInstallDecision
import zed.rainxch.core.domain.model.installation.ApkInstallGate
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.PendingInstallNotice
import zed.rainxch.core.domain.system.PendingInstallNotifier
import zed.rainxch.core.domain.update.UpdateAdvisory
import zed.rainxch.core.domain.utils.AssetFileName
import java.io.File

internal data class ResolvedAutoUpdateAsset(
    val url: String,
    val name: String,
    val downloadName: String,
    val version: String,
    val releaseId: Long?,
    val identity: AssetIdentity,
)

internal data class DownloadedAutoUpdateAsset(
    val asset: ResolvedAutoUpdateAsset,
    val usedMirror: Boolean,
)

internal data class VerifiedAssetFile(
    val filePath: String,
    val asset: ResolvedAutoUpdateAsset,
)

internal fun Context.isActiveNetworkMetered(): Boolean =
    runCatching {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm?.isActiveNetworkMetered == true
    }.getOrDefault(false)

internal fun buildInitialAutoUpdateAsset(
    app: InstalledApp,
    assetName: String,
): ResolvedAutoUpdateAsset {
    val assetUrl = app.latestAssetUrl ?: error("No asset URL for ${app.appName}")
    val latestVersion = app.latestVersion ?: error("No latest version for ${app.appName}")
    return ResolvedAutoUpdateAsset(
        url = assetUrl,
        name = assetName,
        downloadName = AssetFileName.scoped(app.repoOwner, app.repoName, assetName),
        version = latestVersion,
        releaseId = app.latestReleaseId,
        identity =
            AssetIdentity(
                assetId = app.latestAssetId ?: 0L,
                digest = app.latestAssetDigest,
                size = app.latestAssetSize ?: -1L,
            ),
    )
}

internal suspend fun passesApkInstallGate(
    app: InstalledApp,
    currentApp: InstalledApp?,
    filePath: String,
    apkInfo: zed.rainxch.core.domain.model.apk.ApkPackageInfo?,
    installedAppsRepository: InstalledAppsRepository,
): Boolean =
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
            true
        }

        is ApkInstallDecision.PackageMismatch -> {
            Logger.e {
                "AutoUpdateWorker: Package name mismatch for ${app.appName}! " +
                    "Expected: ${gateDecision.expectedPackageName}, got: ${gateDecision.actualPackageName}. " +
                    "Skipping auto-update."
            }
            val _ = File(filePath).delete()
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
            val _ = File(filePath).delete()
            error("Signing fingerprint verification failed for ${app.appName}, blocking auto-update")
        }

        is ApkInstallDecision.VersionCodeDowngrade -> {
            Logger.w {
                "AutoUpdateWorker: Blocking downgrade for ${app.appName}: " +
                    "downloaded versionCode=${gateDecision.candidateVersionCode} < " +
                    "installed=${gateDecision.installedVersionCode}"
            }
            val _ = File(filePath).delete()
            if (currentApp != null) {
                installedAppsRepository.updateApp(
                    currentApp.copy(
                        isUpdateAvailable = false,
                        advisory = UpdateAdvisory.DOWNGRADE_REQUIRED,
                    ),
                )
            }
            false
        }
    }

internal fun notifyPendingUserAction(
    context: Context,
    pendingNotifier: PendingInstallNotifier?,
    app: InstalledApp,
    versionTag: String,
) {
    if (pendingNotifier != null) {
        val _ =
            runCatching {
                pendingNotifier.notifyPending(
                    PendingInstallNotice(
                        packageName = app.packageName,
                        repoOwner = app.repoOwner,
                        repoName = app.repoName,
                        sourceHost = app.sourceHost,
                        appName = app.appName,
                        versionTag = versionTag,
                    ),
                )
            }
    } else {
        val _ =
            runCatching {
                UpdateNotificationHelper.showUpdatesAvailable(
                    context = context,
                    appsWithUpdates = listOf(app),
                    tag = "AutoUpdateWorker",
                )
            }
    }
}

internal fun toAutoUpdateDownloadSpec(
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

internal fun toResolvedAutoUpdateAsset(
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
