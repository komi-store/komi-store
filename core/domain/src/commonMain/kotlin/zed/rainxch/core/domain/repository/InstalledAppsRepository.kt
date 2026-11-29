package zed.rainxch.core.domain.repository

import kotlinx.coroutines.flow.Flow
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.smart_detect.MatchingPreview
import zed.rainxch.core.domain.model.update.RefreshedReleaseResult
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckOutcome
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.utils.ResolvedRelease

interface InstalledAppsRepository {
    fun getAllInstalledApps(): Flow<List<InstalledApp>>

    fun getAppsWithUpdates(): Flow<List<InstalledApp>>

    fun getUpdateCount(): Flow<Int>

    suspend fun getAppByPackage(packageName: String): InstalledApp?

    suspend fun getAppByRepoId(repoId: Long): InstalledApp?

    fun getAppByRepoIdAsFlow(repoId: Long): Flow<InstalledApp?>

    suspend fun getAppsByRepoId(repoId: Long): List<InstalledApp>

    fun getAppsByRepoIdAsFlow(repoId: Long): Flow<List<InstalledApp>>

    suspend fun isAppInstalled(repoId: Long): Boolean

    suspend fun saveInstalledApp(app: InstalledApp)

    suspend fun deleteInstalledApp(packageName: String)

    suspend fun checkForUpdates(packageName: String): Boolean

    suspend fun getUpdateOutcome(packageName: String): UpdateCheckOutcome? = null

    suspend fun checkForUpdatesDetailed(packageName: String): UpdateCheckOutcome =
        if (checkForUpdates(packageName)) {
            UpdateCheckOutcome(UpdateAvailability.UpdateAvailable, UpdateReason.VERSION_ADVANCED)
        } else {
            UpdateCheckOutcome(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)
        }

    // checkForUpdates on a release list the caller already read. A list without this app's
    // release changes nothing.
    suspend fun checkForUpdatesWithReleases(
        packageName: String,
        releases: List<GithubRelease>,
    ): Boolean

    suspend fun checkForUpdatesWithReleasesDetailed(
        packageName: String,
        releases: List<GithubRelease>,
    ): UpdateCheckOutcome =
        if (checkForUpdatesWithReleases(packageName, releases)) {
            UpdateCheckOutcome(UpdateAvailability.UpdateAvailable, UpdateReason.VERSION_ADVANCED)
        } else {
            UpdateCheckOutcome(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)
        }

    // A forced refresh on the Details page records the release and asset that page shows through
    // the same verdict and revision compare-and-set as a window check. The pair is used as given,
    // even when a generic filtered check of the same window would pick another one, and the
    // installed file is never read: only the binding the row already stores is compared.
    suspend fun recordRefreshedRelease(
        packageName: String,
        release: GithubRelease,
        asset: GithubAsset,
    ): RefreshedReleaseResult

    suspend fun resolveTrackedRelease(packageName: String): ResolvedRelease?

    suspend fun checkAllForUpdates()

    @Suppress("LongParameterList")
    suspend fun updateAppVersion(
        packageName: String,
        newTag: String,
        newReleaseId: Long?,
        newAssetId: Long?,
        newAssetDigest: String?,
        newReleasePublishedAt: String? = null,
        newAssetName: String?,
        newAssetUrl: String?,
        newVersionName: String,
        newVersionCode: Long,
        signingFingerprint: String?,
        isPendingInstall: Boolean = true,
    )

    suspend fun clearInstallBinding(packageName: String)

    suspend fun updateApp(app: InstalledApp)

    suspend fun updateInstalledVersion(
        packageName: String,
        installedVersion: String,
        installedVersionName: String?,
        installedVersionCode: Long,
        isUpdateAvailable: Boolean,
    )

    suspend fun updateSigningFingerprint(
        packageName: String,
        signingFingerprint: String,
    )

    suspend fun updatePendingStatus(
        packageName: String,
        isPending: Boolean,
    )

    suspend fun setIncludePreReleases(
        packageName: String,
        enabled: Boolean,
    )

    suspend fun setUpdateCheckEnabled(
        packageName: String,
        enabled: Boolean,
    )

    suspend fun setAssetFilter(
        packageName: String,
        regex: String?,
        fallbackToOlderReleases: Boolean,
    )

    suspend fun setPreferredVariant(
        packageName: String,
        variant: String?,
        tokens: String? = null,
        glob: String? = null,
        pickedIndex: Int? = null,
        siblingCount: Int? = null,
    )

    suspend fun clearPreferredVariant(packageName: String)

    suspend fun setSkippedReleaseTag(
        packageName: String,
        tag: String?,
    )

    fun getAppsWithSkippedReleaseTag(): Flow<List<InstalledApp>>

    suspend fun setPendingInstallFilePath(
        packageName: String,
        path: String?,
        version: String? = null,
        assetName: String? = null,
    )

    suspend fun markAwaitingInstall(
        packageName: String,
        path: String,
        version: String?,
        assetName: String?,
        releaseId: Long? = null,
        assetId: Long? = null,
        releasePublishedAt: String? = null,
        assetDigest: String? = null,
    )

    suspend fun discardParkedInstall(
        packageName: String,
        expectedPath: String?,
    ): ParkedInstallDisposal

    suspend fun previewMatchingAssets(
        owner: String,
        repo: String,
        regex: String?,
        includePreReleases: Boolean,
        fallbackToOlderReleases: Boolean,
    ): MatchingPreview

    suspend fun <R> executeInTransaction(block: suspend () -> R): R
}
