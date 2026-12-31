package zed.rainxch.apps.presentation.model

import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.isReallyInstalled
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.update.UpdateAdvisory
import zed.rainxch.core.domain.update.VersionCoordinate

data class InstalledAppUi(
    val packageName: String,
    val repoId: Long,
    val repoName: String,
    val repoOwner: String,
    val repoOwnerAvatarUrl: String,
    val repoDescription: String?,
    val primaryLanguage: String?,
    val repoUrl: String,
    val installedVersion: String,
    val installedAssetName: String?,
    val installedAssetUrl: String?,
    val latestVersion: String?,
    val latestAssetName: String?,
    val latestAssetUrl: String?,
    val latestAssetSize: Long?,
    val appName: String,
    val installSource: InstallSource,
    val installedAt: Long,
    val lastCheckedAt: Long,
    val lastUpdatedAt: Long,
    val isUpdateAvailable: Boolean,
    val signingFingerprint: String?,
    val updateCheckEnabled: Boolean = true,
    val releaseNotes: String? = "",
    val systemArchitecture: String,
    val fileExtension: String,
    val isPendingInstall: Boolean = false,
    val installedVersionName: String? = null,
    val installedVersionCode: Long = 0L,
    val installedReleasePublishedAt: String? = null,
    val latestVersionName: String? = null,
    val latestVersionCode: Long? = null,
    val latestReleasePublishedAt: String? = null,
    val includePreReleases: Boolean = false,
    val assetFilterRegex: String? = null,
    val fallbackToOlderReleases: Boolean = false,
    val preferredAssetVariant: String? = null,
    val preferredVariantStale: Boolean = false,
    val preferredAssetTokens: String? = null,
    val assetGlobPattern: String? = null,
    val pickedAssetIndex: Int? = null,
    val pickedAssetSiblingCount: Int? = null,
    val pendingInstallFilePath: String? = null,
    val pendingInstallVersion: String? = null,
    val pendingInstallAssetName: String? = null,
    val skippedReleaseTag: String? = null,
    val sourceHost: String? = null,
    val detectAssetRebuildsInRelease: Boolean = true,
    val advisory: UpdateAdvisory? = null,
    val updateReason: UpdateReason? = null,
    val isParkedBuildOutdated: Boolean = false,
) {
    val isReallyInstalled: Boolean
        get() = isReallyInstalled(isPendingInstall, installedVersion)

    val hasActualUpdate: Boolean
        get() = isUpdateAvailable && updateCheckEnabled && (!isPendingInstall || isParkedBuildOutdated)

    // The sync keeps a file whose park was cleared until it can prove the install; that file is not
    // something to offer, so only a live park counts, and only until a newer build is on offer.
    val isReadyToInstall: Boolean
        get() = isPendingInstall && pendingInstallFilePath != null && !hasActualUpdate

    val isRebuiltUpdate: Boolean
        get() = isUpdateAvailable && updateReason == UpdateReason.SAME_VERSION_REPUBLISHED

    val isMutableRollingSlot: Boolean
        get() =
            VersionCoordinate.classify(installedVersion).isMutableRollingSlot ||
                latestVersion?.let { VersionCoordinate.classify(it).isMutableRollingSlot } == true
}
