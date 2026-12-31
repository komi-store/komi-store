package zed.rainxch.details.presentation.components

import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.hasActualUpdate
import zed.rainxch.core.domain.model.installation.isRebuiltUpdate
import zed.rainxch.core.domain.update.VersionCoordinate
import zed.rainxch.core.domain.utils.AssetVariant
import zed.rainxch.core.domain.utils.VersionMath
import zed.rainxch.details.presentation.DetailsState
import zed.rainxch.details.presentation.SectionsLoadPhase

internal data class SmartInstallButtonState(
    val isInstalled: Boolean,
    val normInstalled: String?,
    val normSelected: String?,
    val displaySelected: String?,
    val isSameVersionInstalled: Boolean,
    val isOtherVariant: Boolean,
    val showUpdateAffordance: Boolean,
    val isRebuiltUpdate: Boolean,
    val deferredLoadPending: Boolean,
    val deferredLoadReady: Boolean,
    val isAwaitingReleaseData: Boolean,
)

private data class LiveSameTagBuildSignal(
    val matchesInstalled: Boolean = false,
    val otherVariant: Boolean = false,
    val regressedAsset: Boolean = false,
    val hasRebuildUpdate: Boolean = false,
    val storedUnboundUpdate: Boolean = false,
) {
    val rulesOutUpdate: Boolean
        get() = matchesInstalled || regressedAsset || otherVariant
}

internal fun resolveSmartInstallCtaState(
    state: DetailsState,
    primaryAsset: GithubAsset?,
): SmartInstallButtonState {
    val installedApp = state.installedApp
    val isInstalled = installedApp != null && !installedApp.isPendingInstall
    val isUpdateAvailable = installedApp.hasActualUpdate()
    val normInstalled = installedApp?.installedVersion?.trim()?.takeIf { it.isNotBlank() }
    val selectedRelease = state.selectedRelease
    val normSelected = selectedRelease?.tagName?.trim()?.takeIf { it.isNotBlank() }
    val displaySelected = normSelected?.let(::formatDisplayVersion)
    val selectedIsLatest = isEquivalentTag(normSelected, installedApp?.latestVersion)
    val liveSignal =
        resolveLiveSignal(
            installedApp = installedApp.takeIf { isInstalled },
            normInstalled = normInstalled,
            normSelected = normSelected,
            selectedRelease = selectedRelease,
            primaryAsset = primaryAsset,
            selectedIsLatest = selectedIsLatest,
        )
    val isSameVersionInstalled =
        computeSameVersionInstalled(
            installedApp = installedApp.takeIf { isInstalled },
            normInstalled = normInstalled,
            normSelected = normSelected,
            selectedIsLatestRelease = selectedIsLatest,
            liveSignal = liveSignal,
        )
    val showUpdateAffordance =
        when {
            liveSignal.rulesOutUpdate -> false
            liveSignal.hasRebuildUpdate -> true
            else -> isUpdateAvailable && selectedIsLatest
        }
    val isRollingSlot = normSelected != null && VersionCoordinate.classify(normSelected).isMutableRollingSlot
    val isRebuiltUpdate =
        !isRollingSlot &&
            !liveSignal.otherVariant &&
            (liveSignal.hasRebuildUpdate || (installedApp?.isRebuiltUpdate == true && selectedIsLatest))
    val phase = state.sectionsLoad.phase
    val deferredLoadPending = primaryAsset == null && phase != SectionsLoadPhase.Loaded
    return SmartInstallButtonState(
        isInstalled = isInstalled,
        normInstalled = normInstalled,
        normSelected = normSelected,
        displaySelected = displaySelected,
        isSameVersionInstalled = isSameVersionInstalled,
        isOtherVariant = liveSignal.otherVariant,
        showUpdateAffordance = showUpdateAffordance,
        isRebuiltUpdate = isRebuiltUpdate,
        deferredLoadPending = deferredLoadPending,
        deferredLoadReady = deferredLoadPending && phase != SectionsLoadPhase.Loading,
        isAwaitingReleaseData = isAwaitingReleaseData(primaryAsset, state.areSectionsPending, phase),
    )
}

internal fun isEquivalentTag(
    a: String?,
    b: String?,
): Boolean = VersionMath.isExactSameVersion(a, b) || VersionMath.isSameVersion(a, b)

private fun formatDisplayVersion(tag: String): String = VersionMath.normalizeVersion(tag).takeIf { it.isNotBlank() } ?: tag

private fun isAwaitingReleaseData(
    primaryAsset: GithubAsset?,
    areSectionsPending: Boolean,
    phase: SectionsLoadPhase,
): Boolean =
    primaryAsset == null &&
        areSectionsPending &&
        phase != SectionsLoadPhase.Deferred &&
        phase != SectionsLoadPhase.Failed

@Suppress("LongParameterList")
private fun resolveLiveSignal(
    installedApp: InstalledApp?,
    normInstalled: String?,
    normSelected: String?,
    selectedRelease: GithubRelease?,
    primaryAsset: GithubAsset?,
    selectedIsLatest: Boolean,
): LiveSameTagBuildSignal =
    if (installedApp != null && normInstalled != null && normSelected != null) {
        if (isEquivalentTag(normInstalled, normSelected)) {
            evaluateLiveSameTagBuild(
                installedApp = installedApp,
                normSelected = normSelected,
                selectedRelease = selectedRelease,
                primaryAsset = primaryAsset,
                selectedIsLatestRelease = selectedIsLatest,
            )
        } else {
            LiveSameTagBuildSignal()
        }
    } else {
        LiveSameTagBuildSignal()
    }

private fun evaluateLiveSameTagBuild(
    installedApp: InstalledApp,
    normSelected: String,
    selectedRelease: GithubRelease?,
    primaryAsset: GithubAsset?,
    selectedIsLatestRelease: Boolean,
): LiveSameTagBuildSignal {
    val installedDigest = ArtifactDigest.canonical(installedApp.installedAssetDigest)
    val primaryDigest = ArtifactDigest.canonical(primaryAsset?.digest)
    val matchesInstalled = installedDigest != null && installedDigest == primaryDigest
    if (!matchesInstalled && isOtherVariant(installedApp, selectedRelease, primaryAsset)) {
        return LiveSameTagBuildSignal(otherVariant = true)
    }
    val assetIdDelta = sameReleaseAssetIdDelta(installedApp, selectedRelease?.id, primaryAsset?.id)
    val regressedAsset = assetIdDelta != null && assetIdDelta < 0L
    val hasRebuildUpdate =
        !regressedAsset &&
            !matchesInstalled &&
            hasEligibleLiveRebuild(installedApp, normSelected, installedDigest, primaryDigest, assetIdDelta)
    val storedUnboundUpdate =
        installedApp.installedAssetId == null &&
            installedDigest == null &&
            installedApp.isUpdateAvailable &&
            selectedIsLatestRelease
    return LiveSameTagBuildSignal(
        matchesInstalled = matchesInstalled,
        regressedAsset = regressedAsset,
        hasRebuildUpdate = hasRebuildUpdate,
        storedUnboundUpdate = storedUnboundUpdate,
    )
}

// The universal or FOSS file next to the installed one is no rebuild of it. Names that differ in
// something else, such as a commit hash, count as another variant only while the release still
// has the installed file.
private fun isOtherVariant(
    installedApp: InstalledApp,
    selectedRelease: GithubRelease?,
    primaryAsset: GithubAsset?,
): Boolean {
    val installedName = installedApp.installedAssetName
    if (installedName == null || selectedRelease == null || primaryAsset == null) return false
    val isInstalledVariant = { name: String ->
        AssetVariant.isSameVariant(name, installedName, selectedRelease.tagName, installedApp.installedVersion)
    }
    return !isInstalledVariant(primaryAsset.name) &&
        (
            AssetVariant.extractTokens(primaryAsset.name) != AssetVariant.extractTokens(installedName) ||
                selectedRelease.assets.any { isInstalledVariant(it.name) }
        )
}

private fun hasEligibleLiveRebuild(
    installedApp: InstalledApp,
    normSelected: String,
    installedDigest: String?,
    primaryDigest: String?,
    assetIdDelta: Long?,
): Boolean {
    val eligible =
        !VersionCoordinate.classify(normSelected).isMutableRollingSlot &&
            installedApp.detectAssetRebuildsInRelease &&
            VersionMath.isRebuildCandidate(normSelected, installedApp.installedVersion) &&
            !isEquivalentTag(normSelected, installedApp.skippedReleaseTag)
    val movedForward =
        (installedDigest != null && primaryDigest != null && installedDigest != primaryDigest) ||
            (assetIdDelta != null && assetIdDelta > 0L)
    return eligible && movedForward
}

private fun sameReleaseAssetIdDelta(
    installedApp: InstalledApp,
    selectedReleaseId: Long?,
    primaryAssetId: Long?,
): Long? {
    val sameRelease = selectedReleaseId != null && selectedReleaseId == installedApp.installedReleaseId
    val installedId = installedApp.installedAssetId?.takeIf { it > 0L }
    val liveId = primaryAssetId?.takeIf { it > 0L }
    return if (sameRelease && installedId != null && liveId != null) liveId - installedId else null
}

private fun computeSameVersionInstalled(
    installedApp: InstalledApp?,
    normInstalled: String?,
    normSelected: String?,
    selectedIsLatestRelease: Boolean,
    liveSignal: LiveSameTagBuildSignal,
): Boolean =
    when {
        installedApp == null || normInstalled == null || normSelected == null -> false
        !isEquivalentTag(normInstalled, normSelected) -> false
        liveSignal.matchesInstalled || liveSignal.regressedAsset -> true
        liveSignal.otherVariant || liveSignal.hasRebuildUpdate || liveSignal.storedUnboundUpdate -> false
        else -> !updateOverridesSameTag(installedApp, normSelected, selectedIsLatestRelease)
    }

private fun updateOverridesSameTag(
    installedApp: InstalledApp,
    normSelected: String,
    selectedIsLatestRelease: Boolean,
): Boolean {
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
    return (selectedIsTimestampTracked || latestBuildDiffers) &&
        installedApp.isUpdateAvailable &&
        selectedIsLatestRelease
}
