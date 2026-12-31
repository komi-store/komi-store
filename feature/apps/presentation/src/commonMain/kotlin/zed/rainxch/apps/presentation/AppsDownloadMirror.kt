package zed.rainxch.apps.presentation

import zed.rainxch.apps.presentation.mappers.computeIsBusy
import zed.rainxch.apps.presentation.model.AppItem
import zed.rainxch.apps.presentation.model.InstalledAppUi
import zed.rainxch.apps.presentation.model.UpdateState
import zed.rainxch.core.domain.model.installation.DownloadedArtifact
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.stageDownloadedArtifact
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.DownloadStagePhase
import zed.rainxch.core.domain.system.InstallFailureReason
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.phase
import zed.rainxch.core.domain.utils.VersionMath
import zed.rainxch.core.presentation.utils.downloadFailureResource

internal val transientCardStages =
    setOf(
        DownloadStage.Queued,
        DownloadStage.Downloading,
        DownloadStage.Paused,
        DownloadStage.Installing,
        DownloadStage.AwaitingInstall,
        DownloadStage.Failed,
    )

internal val rowTakeoverStages = transientCardStages - DownloadStage.AwaitingInstall

private val adoptedSuppressionStages =
    setOf(
        DownloadStage.AwaitingInstall,
        DownloadStage.Installing,
        DownloadStage.Completed,
    )

internal fun matchesInstalledRepo(
    entry: OrchestratedDownload,
    app: InstalledAppUi,
): Boolean =
    (entry.repoId != null && entry.repoId == app.repoId) ||
        (entry.repoOwner.equals(app.repoOwner, ignoreCase = true) && entry.repoName.equals(app.repoName, ignoreCase = true))

internal fun matchesAdoptedInstall(
    entry: OrchestratedDownload,
    app: InstalledAppUi,
): Boolean {
    if (!matchesInstalledRepo(entry, app)) return false
    val settledMatch =
        !app.isPendingInstall &&
            app.installedVersion == entry.releaseTag &&
            (app.installedAssetName == null || app.installedAssetName == entry.assetName)
    val pendingMatch =
        app.isPendingInstall &&
            app.pendingInstallVersion == entry.releaseTag &&
            app.pendingInstallAssetName == entry.assetName
    return settledMatch || pendingMatch
}

internal fun transientDownloads(
    snapshot: Map<String, OrchestratedDownload>,
    knownPackages: Set<String>,
    installedApps: List<InstalledAppUi> = emptyList(),
    cardStages: Set<DownloadStage> = transientCardStages,
    takeoverStages: Set<DownloadStage> = rowTakeoverStages,
): List<OrchestratedDownload> =
    snapshot
        .filter { (key, entry) ->
            if (entry.stage !in cardStages) return@filter false
            val hasRow = key in knownPackages
            if (hasRow) {
                entry.takesOverRow(takeoverStages)
            } else {
                !(entry.stage in adoptedSuppressionStages && installedApps.any { matchesAdoptedInstall(entry, it) })
            }
        }.values
        .toList()

internal fun hiddenRowPackages(
    snapshot: Map<String, OrchestratedDownload>,
    knownPackages: Set<String>,
    takeoverStages: Set<DownloadStage> = rowTakeoverStages,
): Set<String> =
    snapshot
        .filter { (key, entry) -> key in knownPackages && entry.takesOverRow(takeoverStages) }
        .keys
        .toSet()

// A failed install keeps the row: its Install or Update button is the retry, and its file stays.
private fun OrchestratedDownload.takesOverRow(takeoverStages: Set<DownloadStage>): Boolean =
    stage in takeoverStages && installFailureReason == null

// A row with neither button could never lose the error, and a newer build on offer has nothing to do with it.
private fun OrchestratedDownload.isOutlivedInstallFailure(app: InstalledAppUi): Boolean =
    installFailureReason != null &&
        if (app.hasActualUpdate) VersionMath.isVersionNewer(app.latestVersion, releaseTag) else !app.isPendingInstall

internal fun resolveRowUpdateState(
    app: InstalledAppUi,
    existingState: UpdateState,
    entry: OrchestratedDownload?,
    hasActiveLocalJob: Boolean,
    failedFallback: String,
): UpdateState =
    when {
        hasActiveLocalJob -> existingState
        entry != null && !entry.isOutlivedInstallFailure(app) ->
            mirroredUpdateState(entry.stage, entry.readableError(), failedFallback, entry.installFailureReason)
        existingState is UpdateState.CheckingUpdate -> existingState
        existingState is UpdateState.Error && existingState.installFailureReason != null -> UpdateState.Idle
        existingState is UpdateState.Error && (app.hasActualUpdate || app.isPendingInstall) -> existingState
        else -> UpdateState.Idle
    }

// The download's own row explains a file that is gone; the exception's text stays out of the app's row.
private fun OrchestratedDownload.readableError(): String? = errorMessage.takeIf { failureCode.downloadFailureResource() == null }

@Suppress("LongParameterList")
internal fun projectAppItemWithProgress(
    item: AppItem,
    entry: OrchestratedDownload?,
    hasActiveLocalJob: Boolean,
    failedFallback: String,
    clearedProgress: MutableList<String>,
    liveProgress: MutableList<Pair<String, Int?>>,
): AppItem {
    val pkg = item.installedApp.packageName
    val nextState =
        resolveRowUpdateState(
            app = item.installedApp,
            existingState = item.updateState,
            entry = entry,
            hasActiveLocalJob = hasActiveLocalJob,
            failedFallback = failedFallback,
        )
    val nextError = (nextState as? UpdateState.Error)?.message
    val nextProgress = if (nextState is UpdateState.Downloading) item.downloadProgress else null
    val nextBusy = computeIsBusy(item.installedApp.isPendingInstall, nextState)
    val updated =
        item.copy(
            updateState = nextState,
            downloadProgress = nextProgress,
            error = nextError,
            isBusy = nextBusy,
        )
    val next = if (updated == item) item else updated
    val exitedDownload =
        next.updateState !is UpdateState.Downloading &&
            (item.updateState is UpdateState.Downloading || item.downloadProgress != null)
    if (exitedDownload) {
        clearedProgress += pkg
    } else if (!hasActiveLocalJob && entry != null && entry.stage.phase == DownloadStagePhase.Live) {
        liveProgress += pkg to entry.progressPercent
    }
    return next
}

internal fun settledCompletedAliasKeys(
    snapshot: Map<String, OrchestratedDownload>,
    installedApps: List<InstalledAppUi>,
): List<String> =
    snapshot.entries
        .filter { (key, entry) ->
            entry.stage == DownloadStage.Completed &&
                key.contains('/') &&
                installedApps.any { app -> !app.isPendingInstall && matchesAdoptedInstall(entry, app) }
        }.map { it.key }

// Recorded from the orchestrator's entry, not the target the update asked for: a refetch can
// move the download to a newer release.
internal fun InstalledApp.markDownloadedUpdate(
    download: OrchestratedDownload,
    versionName: String?,
    versionCode: Long?,
    startedAt: Long? = null,
    filePath: String? = pendingInstallFilePath,
): InstalledApp =
    stageDownloadedArtifact(
        DownloadedArtifact(
            filePath = filePath,
            releaseTag = download.releaseTag,
            releaseId = download.releaseId,
            assetId = download.assetId.takeIf { it > 0L },
            assetName = download.assetName,
            assetUrl = download.downloadUrl,
            assetDigest = download.assetDigest,
            versionName = versionName ?: download.releaseTag,
            versionCode = versionCode,
            startedAt = startedAt,
        ),
    )

internal fun isVersionDowngrade(
    installedVersion: String?,
    targetVersion: String?,
    installedPublishedAt: String? = null,
    targetPublishedAt: String? = null,
): Boolean =
    VersionMath.isProvenVersionDowngrade(
        installedVersion = installedVersion,
        targetVersion = targetVersion,
        installedPublishedAt = installedPublishedAt,
        targetPublishedAt = targetPublishedAt,
    )

internal fun mirroredUpdateState(
    stage: DownloadStage,
    errorMessage: String?,
    failedFallback: String,
    installFailureReason: InstallFailureReason? = null,
): UpdateState =
    when (stage.phase) {
        DownloadStagePhase.Live -> UpdateState.Downloading
        DownloadStagePhase.Installing -> UpdateState.Installing
        DownloadStagePhase.Resting -> UpdateState.Idle
        DownloadStagePhase.Failed -> UpdateState.Error(errorMessage ?: failedFallback, installFailureReason)
    }
