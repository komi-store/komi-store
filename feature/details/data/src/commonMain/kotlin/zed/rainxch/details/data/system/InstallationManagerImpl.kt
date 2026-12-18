package zed.rainxch.details.data.system

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.stageInstall
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.utils.AssetVariant
import zed.rainxch.details.domain.model.ApkValidationResult
import zed.rainxch.details.domain.model.FingerprintCheckResult
import zed.rainxch.details.domain.model.SaveInstalledAppParams
import zed.rainxch.details.domain.model.UpdateInstalledAppParams
import zed.rainxch.details.domain.system.InstallationManager
import kotlin.time.Clock.System
import kotlin.time.ExperimentalTime

@Suppress("LongParameterList")
class InstallationManagerImpl(
    private val installer: Installer,
    private val installedAppsRepository: InstalledAppsRepository,
    private val favouritesRepository: FavouritesRepository,
    private val tweaksRepository: TweaksRepository,
    private val packageMonitor: PackageMonitor,
    private val logger: KomiStoreLogger,
    private val digestVerifier: DigestVerifier? = null,
) : InstallationManager {
    override suspend fun validateApk(
        filePath: String,
        isUpdate: Boolean,
        trackedPackageName: String?,
    ): ApkValidationResult {
        val apkInfo =
            installer.getApkInfoExtractor().extractPackageInfo(filePath)
                ?: return ApkValidationResult.ExtractionFailed

        if (isUpdate && trackedPackageName != null && apkInfo.packageName != trackedPackageName) {
            return ApkValidationResult.PackageMismatch(
                apkPackageName = apkInfo.packageName,
                installedPackageName = trackedPackageName,
            )
        }

        return ApkValidationResult.Valid(apkInfo)
    }

    override suspend fun checkSigningFingerprint(apkInfo: ApkPackageInfo): FingerprintCheckResult {
        val existingApp =
            installedAppsRepository.getAppByPackage(apkInfo.packageName)
                ?: return FingerprintCheckResult.Ok

        // DB may predate fingerprint recording. Fall back to the package actually installed
        // on this device; both sides are still local signatures. Unknown stays silent.
        val expectedFp =
            existingApp.signingFingerprint
                ?: packageMonitor.getInstalledPackageInfo(apkInfo.packageName)?.signingFingerprint
                ?: return FingerprintCheckResult.Ok
        val actualFp = apkInfo.signingFingerprint ?: return FingerprintCheckResult.Ok

        return if (expectedFp == actualFp) {
            FingerprintCheckResult.Ok
        } else {
            FingerprintCheckResult.Mismatch(
                expectedFingerprint = expectedFp,
                actualFingerprint = actualFp,
            )
        }
    }

    @OptIn(ExperimentalTime::class)
    override suspend fun saveNewInstalledApp(params: SaveInstalledAppParams): InstalledApp? =
        try {
            val apkInfo = params.apkInfo
            val repo = params.repo
            val now = System.now().toEpochMilliseconds()
            val pending = params.isPendingInstall
            val resolvedDigest = resolveDigestForParams(params.assetDigest, params.downloadedFilePath, apkInfo.packageName)
            val resolvedParams =
                if (resolvedDigest == params.assetDigest) params else params.copy(assetDigest = resolvedDigest)
            val settledAt =
                if (pending) {
                    now
                } else {
                    safeLastUpdateTime(apkInfo.packageName) ?: now
                }
            val existing = installedAppsRepository.getAppByPackage(apkInfo.packageName)
            val installedApp =
                if (existing != null && pending) {
                    stageOnExistingApp(existing, resolvedParams)
                } else {
                    buildFreshInstalledApp(
                        params = resolvedParams,
                        existing = existing,
                        defaultIncludePreReleases = readDefaultIncludePreReleases(),
                        now = now,
                        boundAt = settledAt,
                    )
                }

            installedAppsRepository.saveInstalledApp(installedApp)

            if (!pending && params.isFavourite) {
                favouritesRepository.updateFavoriteInstallStatus(
                    repoId = repo.id,
                    installed = true,
                    packageName = apkInfo.packageName,
                )
            }

            val reloaded = installedAppsRepository.getAppByPackage(apkInfo.packageName)
            logger.debug("Successfully saved and reloaded app: ${reloaded?.packageName}")
            reloaded
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.error("Failed to save installed app to database: ${t.message}")
            t.printStackTrace()
            null
        }

    private suspend fun readDefaultIncludePreReleases(): Boolean =
        try {
            tweaksRepository.getIncludePreReleases().first()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    private fun stageOnExistingApp(
        existing: InstalledApp,
        params: SaveInstalledAppParams,
    ): InstalledApp {
        val fingerprint =
            AssetVariant.fingerprintFromPickedAsset(
                pickedAssetName = params.assetName,
                siblingAssetCount = params.siblingAssetCount,
                releaseTag = params.releaseTag,
            )
        val serializedTokens = fingerprint?.tokens?.let(AssetVariant::serializeTokens)
        val pickedIndex = params.pickedAssetIndex?.takeIf { it >= 0 }
        val siblingCount = params.siblingAssetCount.takeIf { it > 0 }
        return applyPendingStage(existing, params).copy(
            signingFingerprint = params.apkInfo.signingFingerprint ?: existing.signingFingerprint,
            preferredAssetVariant = fingerprint?.variant ?: existing.preferredAssetVariant,
            preferredAssetTokens = serializedTokens ?: existing.preferredAssetTokens,
            assetGlobPattern = fingerprint?.glob ?: existing.assetGlobPattern,
            pickedAssetIndex = pickedIndex ?: existing.pickedAssetIndex,
            pickedAssetSiblingCount = siblingCount ?: existing.pickedAssetSiblingCount,
        )
    }

    private fun applyPendingStage(
        app: InstalledApp,
        params: SaveInstalledAppParams,
    ): InstalledApp =
        app
            .stageInstall(
                releaseId = params.releaseId,
                assetId = params.assetId,
                assetDigest = params.assetDigest,
                releasePublishedAt = params.releasePublishedAt,
                startedAt = params.startedAt,
                pendingInstallVersionCode = params.apkInfo.versionCode.takeIf { it > 0L },
            ).copy(
                pendingInstallFilePath = params.pendingInstallFilePath ?: app.pendingInstallFilePath,
                pendingInstallVersion = params.releaseTag,
                pendingInstallAssetName = params.assetName,
            )

    private fun buildFreshInstalledApp(
        params: SaveInstalledAppParams,
        existing: InstalledApp?,
        defaultIncludePreReleases: Boolean,
        now: Long,
        boundAt: Long,
    ): InstalledApp {
        val apkInfo = params.apkInfo
        val repo = params.repo
        val pending = params.isPendingInstall
        val canonicalDigest = ArtifactDigest.canonical(params.assetDigest)
        val fingerprint =
            AssetVariant.fingerprintFromPickedAsset(
                pickedAssetName = params.assetName,
                siblingAssetCount = params.siblingAssetCount,
                releaseTag = params.releaseTag,
            )
        val base =
            InstalledApp(
                packageName = apkInfo.packageName,
                repoId = repo.id,
                repoName = repo.name,
                repoOwner = repo.owner.login,
                repoOwnerAvatarUrl = repo.owner.avatarUrl,
                repoDescription = repo.description,
                primaryLanguage = repo.language,
                repoUrl = repo.htmlUrl,
                installedVersion = if (pending) "" else params.releaseTag,
                installedAssetName = params.assetName.takeUnless { pending },
                installedAssetUrl = params.assetUrl.takeUnless { pending },
                installedReleaseId = params.releaseId.takeUnless { pending },
                installedAssetId = params.assetId.takeUnless { pending },
                installedAssetDigest = canonicalDigest.takeUnless { pending },
                installedReleasePublishedAt = params.releasePublishedAt.takeUnless { pending },
                latestVersion = null,
                latestAssetName = null,
                latestAssetUrl = null,
                latestAssetSize = null,
                appName = apkInfo.appName,
                installSource = InstallSource.THIS_APP,
                installedAt = now,
                lastCheckedAt = now,
                lastUpdatedAt = now,
                isUpdateAvailable = false,
                updateCheckEnabled = true,
                releaseNotes = "",
                systemArchitecture = installer.detectSystemArchitecture().name,
                fileExtension = params.assetName.substringAfterLast('.', ""),
                isPendingInstall = pending,
                boundAt = if (pending) null else boundAt,
                installedVersionName = apkInfo.versionName.takeUnless { pending },
                installedVersionCode = if (pending) 0L else apkInfo.versionCode,
                latestVersionName = null,
                latestVersionCode = null,
                signingFingerprint = apkInfo.signingFingerprint ?: existing?.signingFingerprint,
                preferredAssetVariant = fingerprint?.variant,
                preferredAssetTokens = fingerprint?.tokens?.let(AssetVariant::serializeTokens),
                assetGlobPattern = fingerprint?.glob,
                pickedAssetIndex = params.pickedAssetIndex?.takeIf { it >= 0 },
                pickedAssetSiblingCount = params.siblingAssetCount.takeIf { it > 0 },
                includePreReleases = defaultIncludePreReleases,
                sourceHost = params.sourceHost,
            )
        return if (pending) applyPendingStage(base, params) else base
    }

    override suspend fun updateInstalledAppVersion(params: UpdateInstalledAppParams) {
        val resolvedDigest =
            resolveDigestForParams(params.assetDigest, params.downloadedFilePath, params.apkInfo.packageName)
        installedAppsRepository.updateAppVersion(
            packageName = params.apkInfo.packageName,
            newTag = params.releaseTag,
            newReleaseId = params.releaseId,
            newAssetId = params.assetId,
            newAssetDigest = resolvedDigest,
            newReleasePublishedAt = params.releasePublishedAt,
            newAssetName = params.assetName,
            newAssetUrl = params.assetUrl,
            newVersionName = params.apkInfo.versionName,
            newVersionCode = params.apkInfo.versionCode,
            signingFingerprint = params.apkInfo.signingFingerprint,
            isPendingInstall = params.isPendingInstall,
            pendingInstallFilePath = params.pendingInstallFilePath,
            startedAt = params.startedAt,
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun safeLastUpdateTime(packageName: String): Long? =
        try {
            packageMonitor.getInstalledPackageInfo(packageName)?.lastUpdateTime
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun resolveDigestForParams(
        rawDigest: String?,
        downloadedFilePath: String?,
        packageName: String,
    ): String? {
        val canonicalRaw = ArtifactDigest.canonical(rawDigest)
        val verifier = digestVerifier
        return when {
            canonicalRaw != null -> {
                canonicalRaw
            }

            downloadedFilePath == null || verifier == null -> {
                null
            }

            else -> {
                try {
                    ArtifactDigest.canonical(verifier.computeSha256(downloadedFilePath))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn("Could not compute fallback digest for $packageName: ${e.message}")
                    null
                }
            }
        }
    }
}
