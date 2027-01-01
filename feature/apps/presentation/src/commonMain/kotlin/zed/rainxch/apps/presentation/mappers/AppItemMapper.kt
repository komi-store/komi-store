package zed.rainxch.apps.presentation.mappers

import org.jetbrains.compose.resources.getString
import zed.rainxch.apps.presentation.model.AppItem
import zed.rainxch.apps.presentation.model.InstalledAppUi
import zed.rainxch.apps.presentation.model.UpdateState
import zed.rainxch.apps.presentation.model.VersionLabel
import zed.rainxch.apps.presentation.resolveVersionLine
import zed.rainxch.core.domain.update.UpdateAdvisory
import zed.rainxch.core.presentation.utils.formatEpochDate
import zed.rainxch.core.presentation.utils.formatIsoDateOrRaw
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.apps_local_ahead_neutral
import zed.rainxch.githubstore.core.presentation.res.apps_rebuilt_same_version
import zed.rainxch.githubstore.core.presentation.res.apps_recheck_pending
import zed.rainxch.githubstore.core.presentation.res.apps_version_dated

fun computeIsBusy(
    isPendingInstall: Boolean,
    updateState: UpdateState,
): Boolean =
    isPendingInstall ||
        updateState is UpdateState.Downloading ||
        updateState is UpdateState.Installing ||
        updateState is UpdateState.CheckingUpdate

suspend fun InstalledAppUi.toAppItem(
    updateState: UpdateState = UpdateState.Idle,
    downloadProgress: Int? = null,
    error: String? = null,
    isRecheckPending: Boolean = false,
): AppItem {
    val canSkipVersion =
        isUpdateAvailable &&
            !(latestVersion ?: latestVersionName).isNullOrBlank()
    val targetsWaitingFile = isPendingInstall && !hasActualUpdate

    val versionLine =
        resolveVersionLine(
            installedVersion = installedVersion,
            isPendingInstall = targetsWaitingFile,
            pendingInstallVersion = pendingInstallVersion,
            latestVersion = latestVersion.takeIf { isUpdateAvailable },
            installedPublishedAt = installedReleasePublishedAt,
            targetPublishedAt = if (targetsWaitingFile || !isUpdateAvailable) null else latestReleasePublishedAt,
        )
    val idleLine =
        resolveVersionLine(
            installedVersion = installedVersion,
            isPendingInstall = targetsWaitingFile,
            pendingInstallVersion = pendingInstallVersion,
            latestVersion = null,
            installedPublishedAt = installedReleasePublishedAt,
            targetPublishedAt = null,
        )
    val effectiveIsDowngrade =
        if (targetsWaitingFile) {
            versionLine.isDowngrade
        } else {
            advisory == UpdateAdvisory.DOWNGRADE_REQUIRED
        }

    val resolvedVersionLabel = resolvePrimaryVersionLabel(versionLine.targetVersion, isRecheckPending)
    val resolvedIdleVersionLabel =
        resolveIdleVersionLabel(
            targetVersion = idleLine.targetVersion,
            isRecheckPending = isRecheckPending,
        )

    return AppItem(
        installedApp = this,
        updateState = updateState,
        downloadProgress = downloadProgress,
        error = error,
        isBusy = computeIsBusy(isPendingInstall, updateState),
        hasFilter = !assetFilterRegex.isNullOrBlank() || fallbackToOlderReleases,
        hasPin = !preferredAssetVariant.isNullOrBlank(),
        canSkipVersion = canSkipVersion,
        versionLabel = resolvedVersionLabel,
        idleVersionLabel = resolvedIdleVersionLabel,
        versionTargetVersion = versionLine.targetVersion,
        isVersionDowngrade = effectiveIsDowngrade,
        isRecheckPending = isRecheckPending,
    )
}

private suspend fun InstalledAppUi.resolvePrimaryVersionLabel(
    targetVersion: String?,
    isRecheckPending: Boolean,
): VersionLabel {
    val label =
        if (isRebuiltUpdate) {
            VersionLabel(getString(Res.string.apps_rebuilt_same_version))
        } else {
            buildVersionLabel(
                installedVersion = installedVersion,
                targetVersion = targetVersion,
                targetPublishedAt = if (isPendingInstall && !hasActualUpdate) null else latestReleasePublishedAt,
                lastUpdatedAt = lastUpdatedAt,
            )
        }
    return if (isRecheckPending && hasActualUpdate) label.withRecheckPending() else label
}

private suspend fun InstalledAppUi.resolveIdleVersionLabel(
    targetVersion: String?,
    isRecheckPending: Boolean,
): VersionLabel {
    val label =
        if (advisory == UpdateAdvisory.LOCAL_AHEAD_OF_REMOTE && !isUpdateAvailable) {
            VersionLabel(getString(Res.string.apps_local_ahead_neutral))
        } else {
            buildVersionLabel(
                installedVersion = installedVersion,
                targetVersion = targetVersion,
                targetPublishedAt = null,
                lastUpdatedAt = lastUpdatedAt,
            )
        }
    return if (isRecheckPending && !hasActualUpdate) label.withRecheckPending() else label
}

private suspend fun VersionLabel.withRecheckPending(): VersionLabel {
    val suffix = " · ${getString(Res.string.apps_recheck_pending)}"
    return if (target == null) copy(text = text + suffix) else copy(target = target + suffix)
}

private suspend fun buildVersionLabel(
    installedVersion: String,
    targetVersion: String?,
    targetPublishedAt: String?,
    lastUpdatedAt: Long,
): VersionLabel {
    val displayDate =
        if (targetVersion != null) {
            // Release publish times can arrive as a bare date. Formatting one through the local
            // timezone is what shifted it a day back west of UTC, so this goes through the raw-aware
            // helper like the details and security screens do.
            targetPublishedAt?.let { formatIsoDateOrRaw(it) }
        } else {
            formatEpochDate(lastUpdatedAt)
        }

    val version = targetVersion ?: installedVersion
    val dated = if (displayDate != null) getString(Res.string.apps_version_dated, version, displayDate) else version

    return if (targetVersion == null || installedVersion.isBlank()) {
        VersionLabel(dated)
    } else {
        VersionLabel(text = installedVersion, target = dated)
    }
}
