package zed.rainxch.core.domain.model.installation

import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.update.UpdateAdvisory
import zed.rainxch.core.domain.update.VersionCoordinate
import zed.rainxch.core.domain.utils.VersionMath

data class InstalledApp(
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
    val latestReleaseId: Long? = null,
    val latestAssetId: Long? = null,
    val latestAssetDigest: String? = null,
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
    val installedReleaseId: Long? = null,
    val installedAssetId: Long? = null,
    val installedAssetDigest: String? = null,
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
    val pendingInstallReleaseId: Long? = null,
    val pendingInstallAssetId: Long? = null,
    val pendingInstallAssetDigest: String? = null,
    val pendingInstallReleasePublishedAt: String? = null,
    val skippedReleaseTag: String? = null,
    val sourceHost: String? = null,
    val boundAt: Long? = null,
    val pendingInstallVersionCode: Long? = null,
    val pendingInstallStartedAt: Long? = null,
    val detectAssetRebuildsInRelease: Boolean = true,
    val advisory: UpdateAdvisory? = null,
    val updateReason: UpdateReason? = null,
)

const val REBUILT_SAME_VERSION_LABEL = "Rebuilt, same version"

val InstalledApp.isRebuiltUpdate: Boolean
    get() = isUpdateAvailable && updateReason == UpdateReason.SAME_VERSION_REPUBLISHED

fun InstalledApp.rebuiltUpdateLabel(): String? = if (isRebuiltUpdate) REBUILT_SAME_VERSION_LABEL else null

// A staged update for an app that already has an installed identity still counts as installed;
// a first-load placeholder has no installed version until the system proves the package landed.
fun isReallyInstalled(
    pendingInstall: Boolean,
    installedVersion: String,
): Boolean = !pendingInstall || installedVersion.isNotBlank()

fun InstalledApp?.isReallyInstalled(): Boolean = this != null && isReallyInstalled(this.isPendingInstall, this.installedVersion)

// A file that waits for its install stays quiet only while it is the build on offer.
fun InstalledApp?.hasActualUpdate(): Boolean =
    this != null && this.isUpdateAvailable && this.updateCheckEnabled && (!this.isPendingInstall || this.isParkedBuildOutdated)

// No check has answered since the user changed which file is offered, so the stored release must be looked up again first.
val InstalledApp.isRecheckPending: Boolean
    get() = updateCheckEnabled && lastCheckedAt == 0L && latestVersion != null

// Installed from a picked release and not checked since, so a newer release may already exist.
val InstalledApp.isNeverChecked: Boolean
    get() = updateCheckEnabled && lastCheckedAt == 0L && latestVersion == null

val InstalledApp.isParkedBuildOutdated: Boolean
    get() =
        when {
            !isPendingInstall || !isReallyInstalled() || pendingInstallVersion == null || latestVersion == null -> false
            VersionMath.isExactSameVersion(pendingInstallVersion, latestVersion) -> isParkedBuildRepublished
            else -> isOfferNewerThanParkedBuild
        }

// The user can pick a release in Details that the last update check did not know yet, so the file
// stays unless a time or a version proves the offer newer and neither says the opposite.
private val InstalledApp.isOfferNewerThanParkedBuild: Boolean
    get() {
        val isOfferNewer =
            VersionMath.isPublishedAtAfter(latestReleasePublishedAt, pendingInstallReleasePublishedAt) ||
                VersionMath.isVersionNewer(latestVersion, pendingInstallVersion)
        val isParkedNewer =
            VersionMath.isPublishedAtAfter(pendingInstallReleasePublishedAt, latestReleasePublishedAt) ||
                VersionMath.isVersionNewer(pendingInstallVersion, latestVersion)
        return isOfferNewer && !isParkedNewer
    }

// The release still has the tag of the waiting file, but its file was replaced since the download.
val InstalledApp.isParkedBuildRepublished: Boolean
    get() {
        if (!isPendingInstall || !VersionMath.isExactSameVersion(pendingInstallVersion, latestVersion)) return false
        val isRollingSlot = latestVersion?.let { VersionCoordinate.classify(it).isMutableRollingSlot } == true
        // Another file name in a fixed release is another variant the user picked, not a rebuild.
        if (!isRollingSlot && (!detectAssetRebuildsInRelease || pendingInstallAssetName != latestAssetName)) return false
        val parkedId = pendingInstallAssetId?.takeIf { it > 0L }
        val offeredId = latestAssetId?.takeIf { it > 0L }
        return when {
            ArtifactDigest.matches(pendingInstallAssetDigest, latestAssetDigest) -> false

            // Downloaded after the last update check: the waiting file is the replacement.
            parkedId != null && offeredId != null && parkedId > offeredId -> false

            ArtifactDigest.contradicts(pendingInstallAssetDigest, latestAssetDigest) -> true

            else -> parkedId != null && offeredId != null && parkedId != offeredId
        }
    }

data class DownloadedArtifact(
    val filePath: String?,
    val releaseTag: String,
    val releaseId: Long? = null,
    val assetId: Long? = null,
    val assetName: String? = null,
    val assetUrl: String? = null,
    val assetSize: Long? = null,
    val assetDigest: String? = null,
    val releasePublishedAt: String? = null,
    val versionName: String? = null,
    val versionCode: Long? = null,
    val startedAt: Long? = null,
)
