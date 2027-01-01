package zed.rainxch.core.data.services

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.smart_detect.MatchingPreview
import zed.rainxch.core.domain.model.update.RefreshedReleaseResult
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.utils.ResolvedRelease

internal data class AwaitingInstallWrite(
    val packageName: String,
    val path: String,
    val version: String?,
    val assetName: String?,
    val releaseId: Long?,
    val assetId: Long?,
    val releasePublishedAt: String?,
    val assetDigest: String?,
    val versionCode: Long?,
)

internal data class InstallHandoffWrite(
    val packageName: String,
    val startedAt: Long,
)

// The one in-memory installed-apps repository for this module's tests. Every download path writes
// through it, so the recording lists are the contract each test asserts on.
internal class FakeInstalledAppsRepository(
    var tracked: InstalledApp? = null,
    var trackedRelease: ResolvedRelease? = null,
) : InstalledAppsRepository {
    val resolvedPackages = mutableListOf<String>()
    val savedApps = mutableListOf<InstalledApp>()
    val deletedPackages = mutableListOf<String>()
    val awaitingInstallWrites = mutableListOf<AwaitingInstallWrite>()
    val installHandoffWrites = mutableListOf<InstallHandoffWrite>()
    val pendingInstallFilePathWrites = mutableListOf<String?>()
    val pendingStatusWrites = mutableListOf<Pair<String, Boolean>>()
    val discardedParks = mutableListOf<String>()
    val parked = CompletableDeferred<Unit>()
    var pendingPathVersion: String? = null
    var pendingAssetName: String? = null
    var failAwaitingInstall: Exception? = null

    override suspend fun resolveTrackedRelease(packageName: String): ResolvedRelease? {
        resolvedPackages += packageName
        return trackedRelease
    }

    override suspend fun stageInstall(
        packageName: String,
        path: String,
        version: String?,
        assetName: String?,
        releaseId: Long?,
        assetId: Long?,
        releasePublishedAt: String?,
        assetDigest: String?,
        versionCode: Long?,
    ) {
        failAwaitingInstall?.let { throw it }
        awaitingInstallWrites +=
            AwaitingInstallWrite(
                packageName = packageName,
                path = path,
                version = version,
                assetName = assetName,
                releaseId = releaseId,
                assetId = assetId,
                releasePublishedAt = releasePublishedAt,
                assetDigest = assetDigest,
                versionCode = versionCode,
            )
        pendingPathVersion = version
        pendingAssetName = assetName
        parked.complete(Unit)
    }

    override suspend fun setPendingInstallFilePath(
        packageName: String,
        path: String?,
        version: String?,
        assetName: String?,
    ) {
        pendingInstallFilePathWrites += path
        pendingPathVersion = version
        pendingAssetName = assetName
    }

    override suspend fun discardParkedInstall(
        packageName: String,
        expectedPath: String?,
    ): ParkedInstallDisposal {
        discardedParks += "$packageName (expected=$expectedPath)"
        return ParkedInstallDisposal.Discarded
    }

    override suspend fun saveInstalledApp(app: InstalledApp) {
        savedApps += app
    }

    override suspend fun deleteInstalledApp(packageName: String) {
        deletedPackages += packageName
    }

    override suspend fun getAppByPackage(packageName: String): InstalledApp? = tracked

    override suspend fun checkForUpdates(
        packageName: String,
        demand: TaskDemand?,
        userInitiated: Boolean,
    ): Boolean = false

    override suspend fun checkForUpdatesResult(
        packageName: String,
        demand: TaskDemand?,
        userInitiated: Boolean,
    ): UpdateCheckResult = UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)

    override suspend fun checkForUpdatesWithReleases(
        packageName: String,
        releases: List<GithubRelease>,
    ): Boolean = false

    override suspend fun checkForUpdatesWithReleasesResult(
        packageName: String,
        releases: List<GithubRelease>,
    ): UpdateCheckResult = UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)

    override suspend fun recordRefreshedRelease(
        packageName: String,
        release: GithubRelease,
        asset: GithubAsset,
    ): RefreshedReleaseResult =
        RefreshedReleaseResult.Judged(
            UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE),
        )

    override fun getAllInstalledApps(): Flow<List<InstalledApp>> = emptyFlow()

    override fun getAppsWithUpdates(): Flow<List<InstalledApp>> = emptyFlow()

    override fun getUpdateCount(): Flow<Int> = flowOf(0)

    override suspend fun getAppByRepoId(repoId: Long): InstalledApp? = null

    override fun getAppByRepoIdAsFlow(repoId: Long): Flow<InstalledApp?> = flowOf(null)

    override suspend fun getAppsByRepoId(repoId: Long): List<InstalledApp> = emptyList()

    override fun getAppsByRepoIdAsFlow(repoId: Long): Flow<List<InstalledApp>> = emptyFlow()

    override suspend fun isAppInstalled(repoId: Long): Boolean = false

    override suspend fun checkAllForUpdates(
        demand: TaskDemand,
        userInitiated: Boolean,
    ) = Unit

    override suspend fun updateAppVersion(
        packageName: String,
        newTag: String,
        newReleaseId: Long?,
        newAssetId: Long?,
        newAssetDigest: String?,
        newReleasePublishedAt: String?,
        newAssetName: String?,
        newAssetUrl: String?,
        newVersionName: String,
        newVersionCode: Long,
        signingFingerprint: String?,
        isPendingInstall: Boolean,
        pendingInstallFilePath: String?,
        startedAt: Long,
    ) = Unit

    override suspend fun clearInstallBinding(packageName: String) = Unit

    override suspend fun updateApp(app: InstalledApp) = Unit

    override suspend fun recordInstallHandoff(
        packageName: String,
        startedAt: Long,
    ) {
        installHandoffWrites += InstallHandoffWrite(packageName = packageName, startedAt = startedAt)
    }

    override suspend fun updateInstalledVersion(
        packageName: String,
        installedVersion: String,
        installedVersionName: String?,
        installedVersionCode: Long,
        isUpdateAvailable: Boolean,
    ) = Unit

    override suspend fun updateSigningFingerprint(
        packageName: String,
        signingFingerprint: String,
    ) = Unit

    override suspend fun updatePendingStatus(
        packageName: String,
        isPending: Boolean,
    ) {
        pendingStatusWrites += packageName to isPending
    }

    override suspend fun setIncludePreReleases(
        packageName: String,
        enabled: Boolean,
    ) = Unit

    override suspend fun setUpdateCheckEnabled(
        packageName: String,
        enabled: Boolean,
    ) = Unit

    override suspend fun setAssetFilter(
        packageName: String,
        regex: String?,
        fallbackToOlderReleases: Boolean,
    ) = Unit

    override suspend fun setDetectAssetRebuildsInRelease(
        packageName: String,
        enabled: Boolean,
    ) = Unit

    override suspend fun setPreferredVariant(
        packageName: String,
        variant: String?,
        tokens: String?,
        glob: String?,
        pickedIndex: Int?,
        siblingCount: Int?,
    ) = Unit

    override suspend fun clearPreferredVariant(packageName: String) = Unit

    override suspend fun setSkippedReleaseTag(
        packageName: String,
        tag: String?,
    ) = Unit

    override fun getAppsWithSkippedReleaseTag(): Flow<List<InstalledApp>> = emptyFlow()

    override suspend fun previewMatchingAssets(
        owner: String,
        repo: String,
        regex: String?,
        includePreReleases: Boolean,
        fallbackToOlderReleases: Boolean,
    ): MatchingPreview = error("no download path previews matching assets")

    override suspend fun <R> executeInTransaction(block: suspend () -> R): R = block()
}
