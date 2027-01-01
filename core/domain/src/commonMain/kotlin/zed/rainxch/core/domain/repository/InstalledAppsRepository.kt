package zed.rainxch.core.domain.repository

import kotlinx.coroutines.flow.Flow
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.installation.PendingInstallResolution
import zed.rainxch.core.domain.model.installation.hasPendingIdentity
import zed.rainxch.core.domain.model.installation.settleInstallFromEvent
import zed.rainxch.core.domain.model.smart_detect.MatchingPreview
import zed.rainxch.core.domain.model.update.RefreshedReleaseResult
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.utils.ResolvedRelease
import kotlin.time.Clock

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

    suspend fun checkForUpdates(
        packageName: String,
        demand: TaskDemand? = null,
        userInitiated: Boolean = false,
    ): Boolean

    suspend fun getUpdateCheckResult(packageName: String): UpdateCheckResult? = null

    suspend fun checkForUpdatesResult(
        packageName: String,
        demand: TaskDemand? = null,
        userInitiated: Boolean = false,
    ): UpdateCheckResult

    // checkForUpdates on a release list the caller already read. A list older than the stored
    // latest is read again from GitHub. One without a fitting release only takes the offered update
    // back, and only when the list proves that it is gone or no longer wanted.
    suspend fun checkForUpdatesWithReleases(
        packageName: String,
        releases: List<GithubRelease>,
    ): Boolean

    suspend fun checkForUpdatesWithReleasesResult(
        packageName: String,
        releases: List<GithubRelease>,
    ): UpdateCheckResult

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

    suspend fun checkAllForUpdates(
        demand: TaskDemand = TaskDemand.NormalProgress,
        userInitiated: Boolean = false,
    )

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
        pendingInstallFilePath: String? = null,
        startedAt: Long = Clock.System.now().toEpochMilliseconds(),
    )

    suspend fun clearInstallBinding(packageName: String)

    suspend fun anchorInstallTimestampIfUnset(
        packageName: String,
        installedAt: Long,
    ) {}

    suspend fun updateApp(app: InstalledApp)

    // Install facts that must read and rewrite the row inside one transaction: a caller-side
    // snapshot can be stale by the time the write lands.
    suspend fun recordInstallHandoff(
        packageName: String,
        startedAt: Long = Clock.System.now().toEpochMilliseconds(),
    ) {}

    suspend fun settleInstallFromEvent(
        packageName: String,
        tag: String,
        versionName: String,
        versionCode: Long,
        at: Long = Clock.System.now().toEpochMilliseconds(),
    ) {
        val current = getAppByPackage(packageName) ?: return
        if (!current.isPendingInstall && !current.hasPendingIdentity) return
        updateApp(current.settleInstallFromEvent(tag, versionName, versionCode, at))
    }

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

    // Per app, for normal (non-rolling) version tags: whether same-tag rebuilds (in-place asset
    // replacements or delete-and-recreate releases with the same tag) are reported as updates.
    // Rolling tags (nightly, latest, continuous, etc.) always update regardless of this setting.
    suspend fun setDetectAssetRebuildsInRelease(
        packageName: String,
        enabled: Boolean,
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

    suspend fun stageInstall(
        packageName: String,
        path: String,
        version: String?,
        assetName: String?,
        releaseId: Long? = null,
        assetId: Long? = null,
        releasePublishedAt: String? = null,
        assetDigest: String? = null,
        versionCode: Long? = null,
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

suspend fun InstalledAppsRepository.settlePendingInstall(
    packageName: String,
    reached: PendingInstallResolution.Reached,
    at: Long = reached.installedAt ?: Clock.System.now().toEpochMilliseconds(),
) = settleInstallFromEvent(
    packageName = packageName,
    tag = reached.resolvedTag,
    versionName = reached.versionName,
    versionCode = reached.versionCode,
    at = at,
)
