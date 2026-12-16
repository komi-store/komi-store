package zed.rainxch.details.presentation.components

import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.utils.VersionMath
import zed.rainxch.details.presentation.DetailsState
import zed.rainxch.details.presentation.SectionsLoadPhase

internal data class SmartInstallButtonState(
    val isInstalled: Boolean,
    val normInstalled: String?,
    val normSelected: String?,
    val displaySelected: String?,
    val isSameVersionInstalled: Boolean,
    val showUpdateAffordance: Boolean,
    val deferredLoadPending: Boolean,
    val deferredLoadReady: Boolean,
    val isAwaitingReleaseData: Boolean,
)

internal fun resolveSmartInstallCtaState(
    state: DetailsState,
    primaryAsset: GithubAsset?,
): SmartInstallButtonState {
    val installedApp = state.installedApp
    val isInstalled = installedApp != null && !installedApp.isPendingInstall
    val isUpdateAvailable = installedApp?.isUpdateAvailable == true && !installedApp.isPendingInstall
    val normInstalled = installedApp?.installedVersion?.trim()?.takeIf { it.isNotBlank() }
    val normSelected =
        state.selectedRelease
            ?.tagName
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    val displaySelected =
        normSelected?.let { tag ->
            VersionMath.normalizeVersion(tag).takeIf { it.isNotBlank() } ?: tag
        }
    val selectedIsLatestRelease = VersionMath.isExactSameVersion(normSelected, installedApp?.latestVersion)
    val installedForCompare = installedApp?.takeIf { isInstalled }
    val isSameVersionInstalled =
        if (installedForCompare != null && normInstalled != null && normSelected != null) {
            computeSameVersionInstalled(
                installedApp = installedForCompare,
                normInstalled = normInstalled,
                normSelected = normSelected,
                selectedIsLatestRelease = selectedIsLatestRelease,
            )
        } else {
            false
        }
    val phase = state.sectionsLoad.phase
    val deferredLoadPending = primaryAsset == null && phase != SectionsLoadPhase.Loaded
    val deferredLoadReady = deferredLoadPending && phase != SectionsLoadPhase.Loading
    val isAwaitingReleaseData =
        primaryAsset == null &&
            state.areSectionsPending &&
            phase != SectionsLoadPhase.Deferred &&
            phase != SectionsLoadPhase.Failed
    return SmartInstallButtonState(
        isInstalled = isInstalled,
        normInstalled = normInstalled,
        normSelected = normSelected,
        displaySelected = displaySelected,
        isSameVersionInstalled = isSameVersionInstalled,
        showUpdateAffordance = isUpdateAvailable && selectedIsLatestRelease,
        deferredLoadPending = deferredLoadPending,
        deferredLoadReady = deferredLoadReady,
        isAwaitingReleaseData = isAwaitingReleaseData,
    )
}

private fun computeSameVersionInstalled(
    installedApp: InstalledApp,
    normInstalled: String,
    normSelected: String,
    selectedIsLatestRelease: Boolean,
): Boolean {
    if (!VersionMath.isExactSameVersion(normInstalled, normSelected)) return false
    val selectedIsTimestampTracked =
        VersionMath.isTimestampTrackedTag(normSelected) ||
            VersionMath.detectScheme(normSelected) == VersionMath.Scheme.Unknown
    val latestBuildDiffers =
        VersionMath.assetBuildChanged(
            matchedReleaseId = null,
            matchedAssetId = installedApp.latestAssetId,
            matchedDigest = installedApp.latestAssetDigest,
            matchedSize = null,
            storedReleaseId = null,
            storedAssetId = installedApp.installedAssetId,
            storedDigest = installedApp.installedAssetDigest,
            storedSize = null,
        )
    val updateOverridesSameTag =
        (selectedIsTimestampTracked || latestBuildDiffers) &&
            installedApp.isUpdateAvailable &&
            selectedIsLatestRelease
    return !updateOverridesSameTag
}
