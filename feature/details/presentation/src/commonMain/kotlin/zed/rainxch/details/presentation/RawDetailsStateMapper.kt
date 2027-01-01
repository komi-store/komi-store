package zed.rainxch.details.presentation

import kotlinx.collections.immutable.toImmutableList
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.account.github.isEffectivelyPreRelease
import zed.rainxch.core.domain.model.installation.isParkedBuildRepublished
import zed.rainxch.core.domain.utils.VersionMath
import zed.rainxch.core.domain.utils.newestReleasePerPlatform
import zed.rainxch.core.presentation.components.reviews.toUi
import zed.rainxch.details.domain.model.ReleaseCategory
import zed.rainxch.details.presentation.model.TranslationState
import zed.rainxch.details.presentation.utils.releaseLineLabel

internal fun RawDetailsState.toView(): DetailsState {
    val filteredReleases =
        when (selectedReleaseCategory) {
            ReleaseCategory.STABLE -> allReleases.filter { !it.isEffectivelyPreRelease() }
            ReleaseCategory.PRE_RELEASE -> allReleases.filter { it.isEffectivelyPreRelease() }
            ReleaseCategory.ALL -> allReleases
        }.toImmutableList()
    val latestStableRelease =
        allReleases
            .filter { !it.isEffectivelyPreRelease() }
            .maxByOrNull { it.publishedAt }
    val canSwitchToStable = computeCanSwitchToStable(latestStableRelease)
    val isPendingInstallReady = computeIsPendingInstallReady()
    val selectedLine = selectedRelease?.let { releaseLines[it.id] }
    val appReleases =
        if (selectedLine == null) filteredReleases else filteredReleases.filter { releaseLines[it.id] == selectedLine }
    val platformReleases =
        newestReleasePerPlatform(
            releases = appReleases,
            releasePlatforms = { releasePlatforms[it.id].orEmpty() },
            devicePlatform = devicePlatform,
        ).toImmutableList()
    val selectedHasDeviceBuild = selectedRelease?.let { it.id in deviceBuildReleaseIds } ?: true
    val selectedIndex =
        selectedRelease?.let { selected ->
            appReleases.indexOfFirst { it.id == selected.id }
        } ?: -1
    val newerReleasesLackDeviceBuild =
        selectedHasDeviceBuild &&
            selectedIndex > 0 &&
            appReleases.subList(0, selectedIndex).none { it.id in deviceBuildReleaseIds }
    val deviceBuildTarget =
        if (selectedHasDeviceBuild) {
            null
        } else {
            appReleases.firstOrNull { it.id in deviceBuildReleaseIds }
                ?: allReleases.firstOrNull {
                    it.id in deviceBuildReleaseIds && (selectedLine == null || releaseLines[it.id] == selectedLine)
                }
        }

    // Auto-translate (and the manual toggle) only fill the translation states; the page itself
    // renders one text per section, so the displayed content is chosen here.
    val shownReadme = aboutTranslation.visibleTranslation()
    val displayedReadme = shownReadme ?: readmeMarkdown
    val displayedReadmeLanguage =
        if (shownReadme != null) {
            aboutTranslation.targetLanguageDisplayName ?: readmeLanguage
        } else {
            readmeLanguage
        }
    val displayedWhatsNew =
        whatsNewTranslation.visibleTranslation()?.let { translated ->
            selectedRelease?.copy(description = translated)
        } ?: selectedRelease

    // The count includes pull requests, so a repository with issues turned off would still show a number.
    val shownStats = if (repository?.hasIssues == false) stats?.copy(openIssues = 0) else stats

    return DetailsState(
        isLoading = isLoading,
        areSectionsPending = areSectionsPending,
        isCurrentUserOwner = isCurrentUserOwner,
        isRefreshing = isRefreshing,
        refreshCooldownUntilEpochMs = refreshCooldownUntilEpochMs,
        errorMessage = errorMessage,
        accessNotice = accessNotice,
        errorKind = errorKind,
        userProfile = userProfile,
        repository = repository,
        primaryAsset = primaryAsset,
        installableAssets = installableAssets.toImmutableList(),
        selectedRelease = displayedWhatsNew,
        allReleases = allReleases.toImmutableList(),
        releasesLoadFailed = releasesLoadFailed,
        isRetryingReleases = isRetryingReleases,
        isReleaseSelectorVisible = isReleaseSelectorVisible,
        selectedReleaseCategory = selectedReleaseCategory,
        isVersionPickerVisible = isVersionPickerVisible,
        stats = shownStats,
        readmeMarkdown = displayedReadme,
        readmeLanguage = displayedReadmeLanguage,
        sectionsLoad = sectionsLoad,
        installLogs = installLogs.toImmutableList(),
        downloadProgressPercent = downloadProgressPercent,
        downloadedBytes = downloadedBytes,
        totalBytes = totalBytes,
        downloadError = downloadError,
        installError = installError,
        downloadStage = downloadStage,
        isDownloadQueued = isDownloadQueued,
        systemArchitecture = systemArchitecture,
        isObtainiumAvailable = isObtainiumAvailable,
        isObtainiumEnabled = isObtainiumEnabled,
        isAppManagerAvailable = isAppManagerAvailable,
        isAppManagerEnabled = isAppManagerEnabled,
        installedApp = installedApp,
        installedApps = installedApps.toImmutableList(),
        isFavourite = isFavourite,
        isStarred = isStarred,
        isTrackingApp = isTrackingApp,
        isAboutExpanded = isAboutExpanded,
        isWhatsNewExpanded = isWhatsNewExpanded,
        aboutMeasuredHeightPx = aboutMeasuredHeightPx,
        whatsNewMeasuredHeightPx = whatsNewMeasuredHeightPx,
        aboutTranslation = aboutTranslation,
        readmeTranslationTarget = aboutTranslation.targetLanguageCode ?: deviceLanguageCode,
        whatsNewTranslation = whatsNewTranslation,
        isLanguagePickerVisible = isLanguagePickerVisible,
        languagePickerTarget = languagePickerTarget,
        deviceLanguageCode = deviceLanguageCode,
        isComingFromUpdate = isComingFromUpdate,
        downgradeWarning = downgradeWarning,
        signingKeyWarning = signingKeyWarning,
        showExternalInstallerPrompt = showExternalInstallerPrompt,
        pendingInstallFilePath = pendingInstallFilePath,
        showUninstallConfirmation = showUninstallConfirmation,
        showUnlinkConfirmation = showUnlinkConfirmation,
        attestationStatus = attestationStatus,
        stalledStableSinceDays = stalledStableSinceDays,
        mergedChangelog = mergedChangelog,
        mergedChangelogBaseTag = mergedChangelogBaseTag,
        latestStableHasInstallableAsset = latestStableHasInstallableAsset,
        apkInspection = apkInspection,
        isApkInspectSheetVisible = isApkInspectSheetVisible,
        isApkInspectLoading = isApkInspectLoading,
        isApkInspectCoachmarkPending = isApkInspectCoachmarkPending,
        isChannelChipCoachmarkPending = isChannelChipCoachmarkPending,
        showAllPlatforms = showAllPlatforms,
        filteredReleases = filteredReleases,
        latestStableRelease = latestStableRelease,
        canSwitchToStable = canSwitchToStable,
        isPendingInstallReady = isPendingInstallReady,
        devicePlatform = devicePlatform,
        platformReleases = platformReleases,
        releasePlatforms = releasePlatforms,
        deviceBuildReleaseIds = deviceBuildReleaseIds,
        selectedHasDeviceBuild = selectedHasDeviceBuild,
        newerReleasesLackDeviceBuild = newerReleasesLackDeviceBuild,
        deviceBuildTarget = deviceBuildTarget,
        handoff = handoffPlatform?.let { platform -> platformReleases.firstOrNull { it.platform == platform } },
        releaseLines = releaseLines,
        selectedAppLabel = selectedLine?.let { releaseLineLabel(it, repository?.name.orEmpty()) },
        reviewSummary = reviewSummary?.toUi(),
        topReviews = topReviews.map { it.toUi(viewerId = null, votes = emptyMap()) }.toImmutableList(),
        seedColorsEnabled = seedColorsEnabled,
    )
}

internal fun RawDetailsState.latestStableRelease(): GithubRelease? =
    allReleases
        .filter { !it.isEffectivelyPreRelease() }
        .maxByOrNull { it.publishedAt }

private fun RawDetailsState.computeCanSwitchToStable(latestStable: GithubRelease?): Boolean {
    val app = installedApp ?: return false
    val stable = latestStable ?: return false
    if (!latestStableHasInstallableAsset) return false
    val installedIsPreRelease =
        allReleases
            .firstOrNull { VersionMath.isSameVersion(it.tagName, app.installedVersion) }
            ?.isEffectivelyPreRelease()
            ?: (
                VersionMath.isPreReleaseTag(app.installedVersion) ||
                    VersionMath.isPreReleaseTag(app.installedVersionName)
            )
    if (!installedIsPreRelease) return false
    return !VersionMath.isSameVersion(stable.tagName, app.installedVersion)
}

private fun RawDetailsState.computeIsPendingInstallReady(): Boolean {
    val app = installedApp ?: return false
    if (!app.isPendingInstall || app.isParkedBuildRepublished) return false
    val parkedVersion = app.pendingInstallVersion ?: return false
    val parkedAsset = app.pendingInstallAssetName ?: return false
    if (app.pendingInstallFilePath.isNullOrBlank()) return false
    val tag = selectedRelease?.tagName ?: return false
    val assetName = primaryAsset?.name ?: return false
    return parkedVersion == tag && parkedAsset == assetName
}

private fun TranslationState.visibleTranslation(): String? =
    if (isShowingTranslation) {
        translatedText?.takeIf { it.isNotBlank() }
    } else {
        null
    }
