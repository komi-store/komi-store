package zed.rainxch.apps.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import zed.rainxch.apps.domain.repository.AppsRepository
import zed.rainxch.apps.presentation.mappers.computeIsBusy
import zed.rainxch.apps.presentation.mappers.groupedByRepo
import zed.rainxch.apps.presentation.mappers.toAppItem
import zed.rainxch.apps.presentation.mappers.toDomain
import zed.rainxch.apps.presentation.mappers.toUi
import zed.rainxch.apps.presentation.model.AdvancedPreviewMessage
import zed.rainxch.apps.presentation.model.AppItem
import zed.rainxch.apps.presentation.model.AppSortRule
import zed.rainxch.apps.presentation.model.DeviceAppUi
import zed.rainxch.apps.presentation.model.GithubAssetUi
import zed.rainxch.apps.presentation.model.ImportSummaryBucket
import zed.rainxch.apps.presentation.model.InstalledAppUi
import zed.rainxch.apps.presentation.model.LinkStep
import zed.rainxch.apps.presentation.model.UpdateAllProgress
import zed.rainxch.apps.presentation.model.UpdateState
import zed.rainxch.apps.presentation.model.VariantOption
import zed.rainxch.apps.presentation.model.VariantPickerError
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.diagnostics.UiUpdateIndicator
import zed.rainxch.core.domain.diagnostics.projectUpdateIndicator
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.InstallerType
import zed.rainxch.core.domain.model.reviews.RepoRating
import zed.rainxch.core.domain.model.reviews.ReviewTarget
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.ReviewsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.DownloadStagePhase
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.system.phase
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import zed.rainxch.core.domain.utils.AssetFilter
import zed.rainxch.core.domain.utils.AssetVariant
import zed.rainxch.core.presentation.utils.TimeZoneChangeSignal
import zed.rainxch.core.presentation.utils.formatFileSize
import zed.rainxch.core.presentation.utils.toUserMessage
import zed.rainxch.githubstore.core.presentation.res.*
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import zed.rainxch.core.domain.system.DownloadStage as OrchestratorStage

@Suppress("LongParameterList")
class AppsViewModel(
    private val appsRepository: AppsRepository,
    private val installer: Installer,
    private val downloader: Downloader,
    private val installedAppsRepository: InstalledAppsRepository,
    private val syncInstalledAppsUseCase: SyncInstalledAppsUseCase,
    private val logger: KomiStoreLogger,
    private val shareManager: ShareManager,
    private val tweaksRepository: TweaksRepository,
    private val downloadOrchestrator: DownloadOrchestrator,
    private val externalImportRepository: ExternalImportRepository,
    private val systemInstallSerializer: SystemInstallSerializer,
    private val reviewsRepository: ReviewsRepository,
    private val appScope: CoroutineScope,
    private val diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
) : ViewModel() {
    companion object {
        private const val BANNER_THRESHOLD = 1
        private const val UPDATE_CHECK_COOLDOWN_MS = 30 * 60 * 1000L
        private const val RATINGS_RETRY_MS = 5 * 60 * 1000L
    }

    private var hasLoadedInitialData = false
    private val activeUpdates = mutableMapOf<String, Job>()
    private val storedMatchFailures = mutableSetOf<String>()
    private var updateAllJob: Job? = null
    private var lastAutoCheckTimestamp: Long = 0L

    @Volatile
    private var localBannerDismissedAtCount: Int = 0

    private var advancedPreviewJob: Job? = null

    private var ratingsByRepo: Map<Long, RepoRating> = emptyMap()
    private var ratedTargets: Set<ReviewTarget> = emptySet()
    private var ratingsFailedAt: Long? = null
    private var ratingsJob: Job? = null

    private val orchestratedStages = mutableMapOf<String, OrchestratorStage>()

    private var orchestratorSnapshot: Map<String, OrchestratedDownload> = emptyMap()

    private val publishedIndicators = mutableMapOf<String, String>()

    private val _state = MutableStateFlow(AppsState())
    val state =
        _state
            .onStart {
                if (!hasLoadedInitialData) {
                    loadApps()
                    observePendingExternalImports()
                    hasLoadedInitialData = true
                }
            }.map { it.withDerived() }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = AppsState(),
            )

    init {
        observeOrchestratorDownloads()
    }

    private fun AppsState.withDerived(): AppsState {
        val searchedDevice =
            if (deviceAppSearchQuery.isBlank()) {
                deviceApps
            } else {
                deviceApps.filter {
                    it.appName.contains(deviceAppSearchQuery, ignoreCase = true) ||
                        it.packageName.contains(deviceAppSearchQuery, ignoreCase = true)
                }
            }
        val sortedDevice =
            searchedDevice
                .sortedWith(
                    compareBy<DeviceAppUi> { it.installerCategory.sortPriority }
                        .thenBy { it.appName.lowercase() }
                        .thenBy { it.packageName },
                ).toImmutableList()

        val linkAssets =
            run {
                val raw = linkAssetFilter.trim()
                if (raw.isEmpty()) return@run linkInstallableAssets
                val regex =
                    runCatching { Regex(raw, RegexOption.IGNORE_CASE) }.getOrNull()
                        ?: return@run linkInstallableAssets
                linkInstallableAssets.filter { regex.containsMatchIn(it.name) }.toImmutableList()
            }

        val visibleApps = filteredApps.filterNot { it.installedApp.packageName in hiddenRowPackages }

        val pending =
            visibleApps
                .filter {
                    it.installedApp.isPendingInstall && it.installedApp.pendingInstallFilePath != null
                }.toImmutableList()
        val updates =
            visibleApps
                .filter {
                    it.installedApp.isUpdateAvailable &&
                        it.installedApp.updateCheckEnabled &&
                        !it.installedApp.isPendingInstall
                }.toImmutableList()
        val idle =
            visibleApps
                .filter {
                    (!it.installedApp.isUpdateAvailable || !it.installedApp.updateCheckEnabled) &&
                        !it.installedApp.isPendingInstall
                }.toImmutableList()

        return copy(
            filteredDeviceApps = sortedDevice,
            filteredLinkAssets = linkAssets,
            pendingApps = pending,
            updateApps = updates,
            idleApps = idle,
            pendingGroups = pending.groupedByRepo(),
            updateGroups = updates.groupedByRepo(),
            idleGroups = idle.groupedByRepo(),
        )
    }

    private fun observePendingExternalImports() {
        viewModelScope.launch {
            externalImportRepository
                .pendingCandidateCountFlow()
                .combine(tweaksRepository.getExternalImportBannerDismissedAtCount()) { count, dismissedAt ->
                    count to dismissedAt
                }.collect { (count, dismissedAt) ->

                    val effectiveDismissedAt = maxOf(dismissedAt, localBannerDismissedAtCount)
                    val shouldShow = count >= BANNER_THRESHOLD && count > effectiveDismissedAt
                    _state.update {
                        it.copy(
                            pendingExternalImportCount = count,
                            showImportProposalBanner = shouldShow && !it.isExternalImportInFlight,
                        )
                    }
                }
        }
    }

    private val _events = Channel<AppsEvent>(capacity = Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private fun loadApps() {
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true) }

            try {
                val syncResult = syncInstalledAppsUseCase()
                if (syncResult.isFailure) {
                    logger.error("Sync had issues but continuing: ${syncResult.exceptionOrNull()?.message}")
                }

                combine(
                    appsRepository.getApps(),
                    tweaksRepository.getAppsSortRule(),
                    TimeZoneChangeSignal.revision,
                ) { apps, sortStored, _ ->
                    apps to AppSortRule.fromName(sortStored)
                }.collect { (apps, sortRule) ->
                    val appItems =
                        buildList {
                            apps.forEach { domainApp ->
                                add(appItemFor(domainApp))
                            }
                        }.sortedWith(appComparator(sortRule))
                            .toImmutableList()

                    _state.update {
                        it.copy(
                            apps = appItems.map { item -> item.withRating(ratingsByRepo[item.installedApp.repoId]) }.toImmutableList(),
                            sortRule = sortRule,
                            isLoading = false,
                            updateAllButtonEnabled =
                                appItems.any { item ->
                                    item.installedApp.isUpdateAvailable
                                },
                        )
                    }

                    reapplyOrchestratorStages()
                    filterApps()
                    refreshRatings(apps)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to load apps: ${e.message}")
                _state.update {
                    it.copy(isLoading = false)
                }
            }

            autoCheckForUpdatesIfNeeded()
        }
    }

    private suspend fun appItemFor(domainApp: InstalledApp): AppItem {
        val app = domainApp.toUi()
        val outcome = installedAppsRepository.getUpdateCheckResult(app.packageName)
        val existing =
            _state.value.apps.find {
                it.installedApp.packageName == app.packageName
            }
        return app.toAppItem(
            updateState = existing?.updateState ?: UpdateState.Idle,
            downloadProgress = existing?.downloadProgress,
            error = existing?.error,
            updateCheckIncomplete = outcome?.availability is UpdateAvailability.Unknown,
            missingEvidence =
                (outcome?.availability as? UpdateAvailability.Unknown)
                    ?.missing
                    .orEmpty()
                    .map { it.field }
                    .toImmutableList(),
        )
    }

    // Library rows don't come from catalog responses, so their stars come from one summaries call, made
    // again only when the set of repos changes. A failed call leaves the rows without stars; it's tried
    // again on a change after a few minutes, not on every database write that follows.
    private fun refreshRatings(apps: List<InstalledApp>) {
        val targets = apps.associate { it.repoId to ReviewTarget(owner = it.repoOwner, name = it.repoName, host = it.sourceHost) }
        val wanted = targets.values.toSet()
        val retryDue = ratingsFailedAt?.let { System.currentTimeMillis() - it > RATINGS_RETRY_MS } ?: false
        if (wanted == ratedTargets && !retryDue) return
        ratedTargets = wanted
        ratingsFailedAt = null
        ratingsJob?.cancel()
        ratingsJob =
            viewModelScope.launch {
                reviewsRepository
                    .getSummaries(wanted.toList())
                    .onSuccess { byTarget ->
                        ratingsByRepo = targets.mapNotNull { (repoId, target) -> byTarget[target]?.let { repoId to it } }.toMap()
                        _state.update { st ->
                            st.copy(
                                apps = st.apps.map { it.withRating(ratingsByRepo[it.installedApp.repoId]) }.toImmutableList(),
                            )
                        }
                        filterApps()
                    }.onFailure { ratingsFailedAt = System.currentTimeMillis() }
            }
    }

    private fun AppItem.withRating(rating: RepoRating?): AppItem = copy(ratingAverage = rating?.average, ratingCount = rating?.count ?: 0)

    private fun autoCheckForUpdatesIfNeeded() {
        val now = System.currentTimeMillis()
        val lastCheck = maxOf(lastAutoCheckTimestamp, oldestTrackedCheck())
        if (now - lastCheck < UPDATE_CHECK_COOLDOWN_MS) {
            logger.debug("Skipping auto-check: last check was ${(now - lastCheck) / 1000}s ago")
            return
        }
        checkAllForUpdates()
    }

    private fun oldestTrackedCheck(): Long =
        _state.value.apps
            .map { it.installedApp }
            .filter { it.updateCheckEnabled }
            .minOfOrNull { it.lastCheckedAt } ?: 0L

    private fun checkAllForUpdates() {
        viewModelScope.launch {
            lastAutoCheckTimestamp = System.currentTimeMillis()
            _state.update { it.copy(isCheckingForUpdates = true) }
            try {
                syncInstalledAppsUseCase()
                installedAppsRepository.checkAllForUpdates()
                _state.update {
                    it.copy(lastCheckedTimestamp = System.currentTimeMillis())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Check all for updates failed: ${e.message}")
            } finally {
                _state.update { it.copy(isCheckingForUpdates = false) }
            }
        }
    }

    private fun refresh() {
        viewModelScope.launch {
            _state.update { it.copy(isRefreshing = true) }
            try {
                syncInstalledAppsUseCase()
                installedAppsRepository.checkAllForUpdates()
                val now = System.currentTimeMillis()
                lastAutoCheckTimestamp = now
                _state.update { it.copy(lastCheckedTimestamp = now) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Refresh failed: ${e.message}")
            } finally {
                _state.update { it.copy(isRefreshing = false) }
            }
        }
    }

    fun onAction(action: AppsAction) {
        when (action) {
            AppsAction.OnNavigateBackClick -> {
            }

            AppsAction.OnAddFromStarredClick -> {
            }

            is AppsAction.OnSearchChange -> {
                _state.update {
                    it.copy(searchQuery = action.query)
                }

                filterApps()
            }

            is AppsAction.OnSortRuleSelected -> {
                _state.update {
                    it.copy(sortRule = action.sortRule)
                }

                filterApps()

                viewModelScope.launch {
                    try {
                        tweaksRepository.setAppsSortRule(action.sortRule.name)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.error("Failed to persist apps sort rule: ${e.message}")
                    }
                }
            }

            is AppsAction.OnOpenApp -> {
                openApp(action.app)
            }

            is AppsAction.OnUpdateApp -> {
                if (action.app.preferredVariantStale) {
                    openVariantPicker(action.app, resumeUpdateAfterPick = true)
                } else {
                    updateSingleApp(action.app)
                }
            }

            is AppsAction.OnInstallPendingApp -> {
                installPendingApp(action.app)
            }

            is AppsAction.OnDiscardPendingInstall -> {
                _state.update { it.copy(appPendingDiscard = action.app) }
            }

            is AppsAction.OnConfirmDiscardPendingInstall -> {
                _state.update { it.copy(appPendingDiscard = null) }
                discardPendingInstall(action.app)
            }

            AppsAction.OnDismissDiscardPendingDialog -> {
                _state.update { it.copy(appPendingDiscard = null) }
            }

            is AppsAction.OnCancelInProgressDownload -> {
                runOrchestratorAction("cancel", action.key) { downloadOrchestrator.cancel(it) }
            }

            is AppsAction.OnResumeInProgressDownload -> {
                runOrchestratorAction("resume", action.key) { downloadOrchestrator.resume(it) }
            }

            is AppsAction.OnRetryInProgressDownload -> {
                retryInProgressDownload(action.key)
            }

            is AppsAction.OnDiscardInProgressDownload -> {
                runOrchestratorAction("discard", action.key) { downloadOrchestrator.discard(it) }
            }

            is AppsAction.OnInstallInProgressDownload -> {
                runOrchestratorAction("installPending", action.key) {
                    downloadOrchestrator.installPending(it)
                }
            }

            is AppsAction.OnDismissInProgressDownload -> {
                runOrchestratorAction("dismiss", action.key) { downloadOrchestrator.dismiss(it) }
            }

            AppsAction.OnUpdateAll -> {
                updateAllApps()
            }

            AppsAction.OnCancelUpdateAll -> {
                cancelAllUpdates()
            }

            AppsAction.OnCheckAllForUpdates -> {
                checkAllForUpdates()
            }

            AppsAction.OnRefresh -> {
                refresh()
            }

            AppsAction.OnLifecycleResume -> {
                autoCheckForUpdatesIfNeeded()
            }

            AppsAction.OnToggleUpToDateSection -> {
                _state.update { it.copy(isUpToDateSectionExpanded = !it.isUpToDateSectionExpanded) }
            }

            AppsAction.OnToggleUpdatesSection -> {
                _state.update { it.copy(isUpdatesSectionExpanded = !it.isUpdatesSectionExpanded) }
            }

            is AppsAction.OnNavigateToRepo -> {
                viewModelScope.launch {
                    _events.send(
                        AppsEvent.NavigateToRepo(
                            repoId = action.repoId,
                            sourceHost = action.sourceHost,
                            owner = action.owner,
                            repo = action.repo,
                            packageName = action.packageName,
                        ),
                    )
                }
            }

            is AppsAction.OnUninstallApp -> {
                _state.update { it.copy(appPendingUninstall = action.app) }
            }

            AppsAction.OnAddByLinkClick -> {
                openLinkSheet()
            }

            AppsAction.OnDismissLinkSheet -> {
                dismissLinkSheet()
            }

            is AppsAction.OnDeviceAppSearchChange -> {
                _state.update { it.copy(deviceAppSearchQuery = action.query) }
            }

            is AppsAction.OnDeviceAppSelected -> {
                startSmartMatch(action.app)
            }

            is AppsAction.OnLinkSuggestionSelected -> {
                val baseHost = action.sourceHost ?: "github.com"
                _state.update {
                    it.copy(
                        repoUrl = "https://$baseHost/${action.owner}/${action.repo}",
                        repoValidationError = null,
                    )
                }
                validateAndLinkRepo()
            }

            AppsAction.OnLinkEnterUrlManually -> {
                _state.update {
                    it.copy(
                        linkStep = LinkStep.EnterUrl,
                        repoUrl = "",
                        repoValidationError = null,
                        fetchedRepoInfo = null,
                    )
                }
            }

            AppsAction.OnRetryLinkSearch -> {
                val app = _state.value.selectedDeviceApp ?: return
                startSmartMatch(app)
            }

            is AppsAction.OnRepoUrlChanged -> {
                _state.update {
                    it.copy(
                        repoUrl = action.url,
                        repoValidationError = null,
                    )
                }
            }

            AppsAction.OnValidateAndLinkRepo -> {
                validateAndLinkRepo()
            }

            AppsAction.OnBackToAppPicker -> {
                _state.update {
                    it.copy(
                        linkStep = LinkStep.PickApp,
                        selectedDeviceApp = null,
                        repoUrl = "",
                        repoValidationError = null,
                        fetchedRepoInfo = null,
                        linkInstallableAssets = persistentListOf(),
                        linkSelectedAsset = null,
                        linkDownloadProgress = null,
                        linkSuggestions = persistentListOf(),
                        linkSearchError = null,
                        linkSearchLoading = false,
                    )
                }
            }

            AppsAction.OnBackToSmartMatch -> {
                _state.update {
                    it.copy(
                        linkStep = LinkStep.SmartMatch,
                        repoUrl = "",
                        repoValidationError = null,
                        fetchedRepoInfo = null,
                        linkInstallableAssets = persistentListOf(),
                        linkSelectedAsset = null,
                        linkDownloadProgress = null,
                    )
                }
            }

            is AppsAction.OnLinkAssetSelected -> {
                validateWithAsset(action.asset)
            }

            AppsAction.OnBackToEnterUrl -> {
                _state.update {
                    it.copy(
                        linkStep = LinkStep.EnterUrl,
                        linkInstallableAssets = persistentListOf(),
                        linkSelectedAsset = null,
                        linkDownloadProgress = null,
                        linkValidationStatus = null,
                        repoValidationError = null,
                        linkAssetFilter = "",
                        linkAssetFilterError = null,
                        linkFallbackToOlder = false,
                    )
                }
            }

            is AppsAction.OnLinkAssetFilterChanged -> {
                onLinkAssetFilterChanged(action.filter)
            }

            is AppsAction.OnLinkFallbackToggled -> {
                _state.update { it.copy(linkFallbackToOlder = action.enabled) }
            }

            is AppsAction.OnTogglePreReleases -> {
                togglePreReleases(action.packageName, action.enabled)
            }

            is AppsAction.OnToggleUpdateCheck -> {
                toggleUpdateCheck(action.packageName, action.enabled)
            }

            is AppsAction.OnToggleDetectAssetRebuildsInRelease -> {
                toggleDetectAssetRebuildsInRelease(action.packageName, action.enabled)
            }

            is AppsAction.OnSkipReleaseTag -> {
                skipReleaseTag(action.packageName, action.tag)
            }

            is AppsAction.OnUnskipReleaseTag -> {
                unskipReleaseTag(action.packageName)
            }

            is AppsAction.OnOpenAdvancedSettings -> {
                openAdvancedSettings(action.app)
            }

            AppsAction.OnDismissAdvancedSettings -> {
                _state.update {
                    it.copy(
                        advancedSettingsApp = null,
                        advancedFilterDraft = "",
                        advancedFallbackDraft = false,
                        advancedFilterError = null,
                        advancedPreviewLoading = false,
                        advancedPreviewMatched = persistentListOf(),
                        advancedPreviewTag = null,
                        advancedPreviewMessage = null,
                        advancedSavingFilter = false,
                        advancedRebuildSaving = false,
                    )
                }
                advancedPreviewJob?.cancel()
                advancedPreviewJob = null
            }

            is AppsAction.OnAdvancedFilterChanged -> {
                onAdvancedFilterChanged(action.filter)
            }

            is AppsAction.OnAdvancedFallbackToggled -> {
                _state.update { it.copy(advancedFallbackDraft = action.enabled) }
                schedulePreviewRefresh()
            }

            AppsAction.OnAdvancedSaveFilter -> {
                saveAdvancedSettings()
            }

            AppsAction.OnAdvancedClearFilter -> {
                _state.update {
                    it.copy(
                        advancedFilterDraft = "",
                        advancedFilterError = null,
                    )
                }
                schedulePreviewRefresh()
            }

            AppsAction.OnAdvancedRefreshPreview -> {
                refreshAdvancedPreview()
            }

            is AppsAction.OnOpenVariantPicker -> {
                openVariantPicker(action.app, action.resumeUpdateAfterPick)
            }

            AppsAction.OnDismissVariantPicker -> {
                _state.update {
                    it.copy(
                        variantPickerApp = null,
                        variantPickerOptions = persistentListOf(),
                        variantPickerCurrentVariant = null,
                        variantPickerError = null,
                        variantPickerLoading = false,
                        variantPickerResumeUpdateAfterPick = false,
                    )
                }
            }

            is AppsAction.OnVariantSelected -> {
                saveVariantSelection(action.variant)
            }

            AppsAction.OnResetVariantToAuto -> {
                saveVariantSelection(null)
            }

            AppsAction.OnExportApps -> {
                exportApps()
            }

            AppsAction.OnExportObtainium -> {
                exportObtainium()
            }

            AppsAction.OnImportApps -> {
                importAppsFromFile()
            }

            AppsAction.OnDismissImportSummary -> {
                _state.update {
                    it.copy(importSummary = null, expandedImportBuckets = persistentSetOf())
                }
            }

            is AppsAction.OnToggleImportSummaryBucket -> {
                _state.update {
                    val next =
                        if (action.bucket in it.expandedImportBuckets) {
                            it.expandedImportBuckets - action.bucket
                        } else {
                            it.expandedImportBuckets + action.bucket
                        }
                    it.copy(expandedImportBuckets = next.toImmutableSet())
                }
            }

            is AppsAction.OnUninstallConfirmed -> {
                uninstallApp(action.app)
                _state.update { it.copy(appPendingUninstall = null) }
            }

            AppsAction.OnDismissUninstallDialog -> {
                _state.update { it.copy(appPendingUninstall = null) }
            }

            AppsAction.OnImportProposalReview -> {
                val current = _state.value.pendingExternalImportCount

                localBannerDismissedAtCount = maxOf(localBannerDismissedAtCount, current)
                _state.update { it.copy(showImportProposalBanner = false) }
                viewModelScope.launch {
                    runCatching { tweaksRepository.setExternalImportBannerDismissedAtCount(current) }
                    _events.send(AppsEvent.NavigateToExternalImport)
                }
            }

            AppsAction.OnImportProposalDismiss -> {
                val current = _state.value.pendingExternalImportCount
                localBannerDismissedAtCount = maxOf(localBannerDismissedAtCount, current)
                _state.update { it.copy(showImportProposalBanner = false) }
                viewModelScope.launch {
                    runCatching { tweaksRepository.setExternalImportBannerDismissedAtCount(current) }
                }
            }

            AppsAction.OnRescanForGithubApps -> {
                localBannerDismissedAtCount = 0
                _state.update { it.copy(showImportProposalBanner = false) }
                viewModelScope.launch {
                    runCatching { tweaksRepository.setExternalImportBannerDismissedAtCount(0) }
                    _events.send(AppsEvent.NavigateToExternalImport)
                }
            }
        }
    }

    private fun filterApps() {
        _state.update { current ->
            current.copy(
                filteredApps = computeFilteredApps(current.apps, current.searchQuery, current.sortRule),
            )
        }
        reportUpdateIndicators(_state.value.apps)
    }

    private fun reportUpdateIndicators(apps: List<AppItem>) {
        for (item in apps) {
            val app = item.installedApp
            val indicator =
                projectUpdateIndicator(
                    isPendingInstall = app.isPendingInstall,
                    updateCheckEnabled = app.updateCheckEnabled,
                    isUpdateAvailable = app.isUpdateAvailable,
                    updateCheckIncomplete = item.updateCheckIncomplete,
                )
            val previous = publishedIndicators[app.packageName]
            if (previous == "${indicator.outcome}|${indicator.checkState}") continue
            publishedIndicators[app.packageName] = "${indicator.outcome}|${indicator.checkState}"
            diagnosticReporter.report(
                UiUpdateIndicator(
                    outcome = indicator.outcome,
                    surface = "library",
                    source = "persistedSnapshot",
                    checkState = indicator.checkState,
                    operationId = null,
                ),
            )
        }
        publishedIndicators.keys.retainAll(apps.mapTo(mutableSetOf()) { it.installedApp.packageName })
    }

    private fun computeFilteredApps(
        apps: ImmutableList<AppItem>,
        query: String,
        sortRule: AppSortRule = _state.value.sortRule,
    ): ImmutableList<AppItem> =
        if (query.isBlank()) {
            apps
                .sortedWith(appComparator(sortRule))
                .toImmutableList()
        } else {
            apps
                .filter { appItem ->
                    appItem.installedApp.appName.contains(query, ignoreCase = true) ||
                        appItem.installedApp.repoOwner.contains(query, ignoreCase = true)
                }.sortedWith(appComparator(sortRule))
                .toImmutableList()
        }

    private fun appComparator(sortRule: AppSortRule): Comparator<AppItem> {
        val updatesFirst = compareByDescending<AppItem> { it.installedApp.isUpdateAvailable }
        return when (sortRule) {
            AppSortRule.UpdatesFirst -> {
                updatesFirst
                    .thenByDescending { it.installedApp.latestReleasePublishedAt ?: "" }
                    .thenBy { it.installedApp.appName.lowercase() }
            }

            AppSortRule.RecentlyUpdated -> {
                compareByDescending<AppItem> { it.installedApp.lastUpdatedAt }
                    .thenByDescending { it.installedApp.isUpdateAvailable }
                    .thenBy { it.installedApp.appName.lowercase() }
            }

            AppSortRule.Name -> {
                compareBy<AppItem> { it.installedApp.appName.lowercase() }
                    .thenByDescending { it.installedApp.isUpdateAvailable }
            }
        }
    }

    private fun togglePreReleases(
        packageName: String,
        enabled: Boolean,
    ) {
        viewModelScope.launch {
            try {
                installedAppsRepository.setIncludePreReleases(packageName, enabled)
                installedAppsRepository.checkForUpdates(packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to toggle pre-releases for $packageName: ${e.message}")
            }
        }
    }

    private fun toggleUpdateCheck(
        packageName: String,
        enabled: Boolean,
    ) {
        viewModelScope.launch {
            try {
                installedAppsRepository.setUpdateCheckEnabled(packageName, enabled)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to toggle update check for $packageName: ${e.message}")
            }
        }
    }

    private fun toggleDetectAssetRebuildsInRelease(
        packageName: String,
        enabled: Boolean,
    ) {
        if (_state.value.advancedRebuildSaving) return
        _state.update { it.copy(advancedRebuildSaving = true) }
        viewModelScope.launch {
            try {
                installedAppsRepository.setDetectAssetRebuildsInRelease(packageName, enabled)
                _state.update { current ->
                    val app = current.advancedSettingsApp
                    current.copy(
                        advancedRebuildSaving = false,
                        advancedSettingsApp =
                            if (app?.packageName == packageName) {
                                app.copy(detectAssetRebuildsInRelease = enabled)
                            } else {
                                app
                            },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(advancedRebuildSaving = false) }
                logger.error("Failed to toggle asset rebuild detection for $packageName: ${e.message}")
                _events.send(AppsEvent.ShowError(getString(Res.string.apps_detect_asset_rebuilds_error)))
            }
        }
    }

    private fun skipReleaseTag(
        packageName: String,
        tag: String,
    ) {
        val trimmed = tag.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            try {
                installedAppsRepository.setSkippedReleaseTag(packageName, trimmed)
                _events.send(AppsEvent.ShowSuccess(getString(Res.string.apps_skip_version_snackbar, trimmed)))
                installedAppsRepository.checkForUpdates(packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to skip release $trimmed for $packageName: ${e.message}")
                _events.send(AppsEvent.ShowError(getString(Res.string.apps_skip_version_error)))
            }
        }
    }

    private fun unskipReleaseTag(packageName: String) {
        viewModelScope.launch {
            try {
                installedAppsRepository.setSkippedReleaseTag(packageName, null)
                installedAppsRepository.checkForUpdates(packageName)
                _events.send(AppsEvent.ShowSuccess(getString(Res.string.apps_unskip_version_snackbar)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to unskip release for $packageName: ${e.message}")
                _events.send(AppsEvent.ShowError(getString(Res.string.apps_unskip_version_error)))
            }
        }
    }

    private fun openAdvancedSettings(app: InstalledAppUi) {
        _state.update {
            it.copy(
                advancedSettingsApp = app,
                advancedFilterDraft = app.assetFilterRegex.orEmpty(),
                advancedFallbackDraft = app.fallbackToOlderReleases,
                advancedFilterError = null,
                advancedPreviewLoading = true,
                advancedPreviewMatched = persistentListOf(),
                advancedPreviewTag = null,
                advancedPreviewMessage = null,
                advancedSavingFilter = false,
                advancedRebuildSaving = false,
            )
        }
        refreshAdvancedPreview()
    }

    private fun onAdvancedFilterChanged(value: String) {
        val parseResult = AssetFilter.parse(value)
        val errorKey = parseResult?.exceptionOrNull()?.let { "invalid" }
        _state.update {
            it.copy(
                advancedFilterDraft = value,
                advancedFilterError = errorKey,
            )
        }
        if (errorKey == null) schedulePreviewRefresh()
    }

    private fun schedulePreviewRefresh() {
        advancedPreviewJob?.cancel()
        advancedPreviewJob =
            viewModelScope.launch {
                delay(350.milliseconds)
                refreshAdvancedPreview()
            }
    }

    private fun refreshAdvancedPreview() {
        val app = _state.value.advancedSettingsApp ?: return
        val draftFilter = _state.value.advancedFilterDraft
        val draftFallback = _state.value.advancedFallbackDraft

        val parseResult = AssetFilter.parse(draftFilter)
        if (parseResult != null && parseResult.isFailure) {
            _state.update {
                it.copy(
                    advancedPreviewLoading = false,
                    advancedPreviewMatched = persistentListOf(),
                    advancedPreviewTag = null,
                    advancedPreviewMessage = null,
                    advancedFilterError = "invalid",
                )
            }
            return
        }

        advancedPreviewJob?.cancel()
        advancedPreviewJob =
            viewModelScope.launch {
                _state.update { it.copy(advancedPreviewLoading = true) }
                try {
                    val preview =
                        installedAppsRepository.previewMatchingAssets(
                            owner = app.repoOwner,
                            repo = app.repoName,
                            regex = draftFilter.takeIf { it.isNotBlank() },
                            includePreReleases = app.includePreReleases,
                            fallbackToOlderReleases = draftFallback,
                        )
                    _state.update {
                        it.copy(
                            advancedPreviewLoading = false,
                            advancedPreviewMatched =
                                preview.matchedAssets
                                    .map { asset -> asset.toUi() }
                                    .toImmutableList(),
                            advancedPreviewTag = preview.release?.tagName,
                            advancedPreviewMessage =
                                if (preview.matchedAssets.isEmpty() && preview.regexError == null) {
                                    AdvancedPreviewMessage.NoMatch
                                } else {
                                    null
                                },
                            advancedFilterError =
                                if (preview.regexError != null) "invalid" else null,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.error("Failed to preview matching assets: ${e.message}")
                    _state.update {
                        it.copy(
                            advancedPreviewLoading = false,
                            advancedPreviewMatched = persistentListOf(),
                            advancedPreviewTag = null,
                            advancedPreviewMessage = AdvancedPreviewMessage.PreviewFailed,
                        )
                    }
                }
            }
    }

    private fun openVariantPicker(
        app: InstalledAppUi,
        resumeUpdateAfterPick: Boolean,
    ) {
        _state.update {
            it.copy(
                variantPickerApp = app,
                variantPickerLoading = true,
                variantPickerOptions = persistentListOf(),
                variantPickerCurrentVariant = app.preferredAssetVariant,
                variantPickerError = null,
                variantPickerResumeUpdateAfterPick = resumeUpdateAfterPick,
            )
        }
        viewModelScope.launch {
            try {
                val preview =
                    installedAppsRepository.previewMatchingAssets(
                        owner = app.repoOwner,
                        repo = app.repoName,
                        regex = app.assetFilterRegex,
                        includePreReleases = app.includePreReleases,
                        fallbackToOlderReleases = app.fallbackToOlderReleases,
                    )

                val variantOptions =
                    buildList {
                        preview.matchedAssets.forEach { asset ->
                            val variant = AssetVariant.extract(asset.name, preview.release?.tagName)
                            if (!variant.isNullOrEmpty()) {
                                add(
                                    VariantOption(
                                        assetId = asset.id,
                                        variant = variant,
                                        subtitle =
                                            getString(
                                                Res.string.apps_variant_subtitle,
                                                asset.name,
                                                formatFileSize(asset.size),
                                            ),
                                    ),
                                )
                            }
                        }
                    }
                _state.update {
                    it.copy(
                        variantPickerLoading = false,
                        variantPickerOptions = variantOptions.toImmutableList(),
                        variantPickerError =
                            when {
                                preview.matchedAssets.isEmpty() -> VariantPickerError.NoAssets
                                variantOptions.isEmpty() -> VariantPickerError.NoPinnableVariants
                                else -> null
                            },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to load variant picker for ${app.packageName}: ${e.message}")
                _state.update {
                    it.copy(
                        variantPickerLoading = false,
                        variantPickerError = VariantPickerError.LoadFailed,
                    )
                }
            }
        }
    }

    private fun saveVariantSelection(variant: String?) {
        val app = _state.value.variantPickerApp ?: return
        val resume = _state.value.variantPickerResumeUpdateAfterPick

        viewModelScope.launch {
            try {
                installedAppsRepository.setPreferredVariant(
                    packageName = app.packageName,
                    variant = variant,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to save preferred variant for ${app.packageName}: ${e.message}")
                _state.update { it.copy(variantPickerError = VariantPickerError.SaveFailed) }
                return@launch
            }

            _state.update {
                it.copy(
                    variantPickerApp = null,
                    variantPickerOptions = persistentListOf(),
                    variantPickerCurrentVariant = null,
                    variantPickerError = null,
                    variantPickerLoading = false,
                    variantPickerResumeUpdateAfterPick = false,
                )
            }

            if (resume) {
                val refreshed =
                    runCatching { installedAppsRepository.getAppByPackage(app.packageName) }
                        .getOrNull()
                        ?.toUi()
                if (refreshed != null) {
                    updateSingleApp(refreshed)
                }
            }
        }
    }

    private fun saveAdvancedSettings() {
        val app = _state.value.advancedSettingsApp ?: return
        val draftFilter = _state.value.advancedFilterDraft.trim()
        val draftFallback = _state.value.advancedFallbackDraft

        val parseResult = AssetFilter.parse(draftFilter)
        if (parseResult != null && parseResult.isFailure) {
            _state.update { it.copy(advancedFilterError = "invalid") }
            return
        }

        viewModelScope.launch {
            _state.update { it.copy(advancedSavingFilter = true) }
            try {
                installedAppsRepository.setAssetFilter(
                    packageName = app.packageName,
                    regex = draftFilter.takeIf { it.isNotEmpty() },
                    fallbackToOlderReleases = draftFallback,
                )
                _state.update {
                    it.copy(
                        advancedSettingsApp = null,
                        advancedFilterDraft = "",
                        advancedFallbackDraft = false,
                        advancedFilterError = null,
                        advancedPreviewLoading = false,
                        advancedPreviewMatched = persistentListOf(),
                        advancedPreviewTag = null,
                        advancedPreviewMessage = null,
                        advancedSavingFilter = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to save advanced settings: ${e.message}")
                _state.update {
                    it.copy(
                        advancedSavingFilter = false,
                        advancedPreviewMessage = AdvancedPreviewMessage.SaveFailed,
                    )
                }
            }
        }
    }

    private fun uninstallApp(app: InstalledAppUi) {
        viewModelScope.launch {
            try {
                installer.uninstall(app.packageName)
                logger.debug("Requested uninstall for ${app.packageName}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to request uninstall for ${app.packageName}: ${e.message}")
                _events.send(
                    AppsEvent.ShowError(
                        getString(Res.string.failed_to_uninstall, app.appName),
                    ),
                )
            }
        }
    }

    private fun openApp(app: InstalledAppUi) {
        viewModelScope.launch {
            try {
                appsRepository.openApp(
                    installedApp = app.toDomain(),
                    onCantLaunchApp = {
                        viewModelScope.launch {
                            _events.send(
                                AppsEvent.ShowError(
                                    getString(
                                        Res.string.cannot_launch,
                                        app.appName,
                                    ),
                                ),
                            )
                        }
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to open app: ${e.message}")
                _events.send(
                    AppsEvent.ShowError(
                        getString(
                            Res.string.failed_to_open,
                            app.appName,
                        ),
                    ),
                )
            }
        }
    }

    private class NoReleaseFoundException(
        appName: String,
    ) : IllegalStateException("No release found for $appName")

    private data class UpdateTarget(
        val tag: String,
        val releaseId: Long?,
        val asset: GithubAsset,
        val fromStoredMatch: Boolean,
    )

    private suspend fun resolveUpdateTarget(app: InstalledAppUi): UpdateTarget =
        storedUpdateTarget(app.packageName) ?: lookUpUpdateTarget(app)

    private suspend fun storedUpdateTarget(packageName: String): UpdateTarget? {
        if (packageName in storedMatchFailures) return null
        val row =
            try {
                installedAppsRepository.getAppByPackage(packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Could not read the stored update match for $packageName: ${e.message}")
                null
            } ?: return null
        val tag = row.latestVersion ?: return null
        val name = row.latestAssetName?.takeIf { installer.isAssetInstallable(it) } ?: return null
        val url = row.latestAssetUrl?.takeIf { it.isNotBlank() } ?: return null
        val assetId = row.latestAssetId ?: return null
        return UpdateTarget(
            tag = tag,
            releaseId = row.latestReleaseId,
            asset =
                GithubAsset(
                    id = assetId,
                    name = name,
                    contentType = "application/octet-stream",
                    size = row.latestAssetSize ?: 0L,
                    downloadUrl = url,
                    digest = row.latestAssetDigest,
                ),
            fromStoredMatch = true,
        )
    }

    private suspend fun lookUpUpdateTarget(app: InstalledAppUi): UpdateTarget {
        val resolution =
            try {
                installedAppsRepository.resolveTrackedRelease(app.packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to resolve the tracked release: ${e.message}")
                throw IllegalStateException("Failed to fetch latest release: ${e.message}")
            } ?: throw NoReleaseFoundException(app.appName)

        return UpdateTarget(
            tag = resolution.release.tagName,
            releaseId = resolution.release.id,
            asset = resolution.primaryAsset,
            fromStoredMatch = false,
        )
    }

    // The release window comes back empty both when nothing matches and when the fetch failed, so
    // this must not touch the park: report it once and go idle instead of leaving an error on the row.
    private suspend fun reportMissingRelease(
        app: InstalledAppUi,
        cause: Throwable,
    ) {
        logger.warn("No release to install for ${app.packageName}: ${cause.message}")
        updateAppState(app.packageName, UpdateState.Idle)
        _events.send(AppsEvent.ShowError(getString(Res.string.apps_no_release_found)))
    }

    private fun updateSingleApp(
        app: InstalledAppUi,
        waitForInstallGate: Boolean = false,
    ) {
        if (activeUpdates.containsKey(app.packageName)) {
            logger.debug("Update already in progress for ${app.packageName}")
            return
        }

        val job =
            viewModelScope.launch {
                try {
                    updateAppState(app.packageName, UpdateState.CheckingUpdate)

                    val target = resolveUpdateTarget(app)
                    val primaryAsset = target.asset

                    logger.debug(
                        "Update: ${app.appName} from ${app.installedVersion} to ${target.tag}, " +
                            "asset: ${primaryAsset.name}, stored match: ${target.fromStoredMatch}",
                    )

                    val latestAssetName = primaryAsset.name
                    val latestVersion = target.tag

                    val ext = latestAssetName.substringAfterLast('.', "").lowercase()
                    installer.ensurePermissionsOrThrow(ext)

                    val existingPath = downloader.getDownloadedFilePath(latestAssetName)
                    if (existingPath != null) {
                        val file = File(existingPath)
                        try {
                            val apkInfo =
                                installer.getApkInfoExtractor().extractPackageInfo(existingPath)
                            val normalizedExisting =
                                apkInfo?.versionName?.removePrefix("v")?.removePrefix("V") ?: ""
                            val normalizedLatest =
                                latestVersion.removePrefix("v").removePrefix("V")
                            if (normalizedExisting != normalizedLatest) {
                                val deleted = file.delete()
                                logger.debug("Deleted mismatched existing file ($normalizedExisting != $normalizedLatest): $deleted")
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logger.debug("Failed to extract APK info for existing file: ${e.message}")
                            val deleted = file.delete()
                            logger.debug("Deleted unextractable existing file: $deleted")
                        }
                    }

                    updateAppState(app.packageName, UpdateState.Downloading)

                    val installerType =
                        try {
                            tweaksRepository.getInstallerType().first()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            InstallerType.DEFAULT
                        }
                    val policy =
                        when (installerType) {
                            InstallerType.SHIZUKU -> InstallPolicy.AlwaysInstall
                            InstallerType.DHIZUKU -> InstallPolicy.AlwaysInstall
                            InstallerType.ROOT -> InstallPolicy.AlwaysInstall
                            InstallerType.DEFAULT -> InstallPolicy.InstallWhileForeground
                            InstallerType.THIRD_PARTY -> InstallPolicy.InstallWhileForeground
                        }

                    downloadOrchestrator.enqueue(
                        DownloadSpec(
                            packageName = app.packageName,
                            repoOwner = app.repoOwner,
                            repoName = app.repoName,
                            repoId = app.repoId,
                            sourceHost = app.sourceHost,
                            repoOwnerAvatarUrl = app.repoOwnerAvatarUrl,
                            repoDescription = app.repoDescription,
                            asset = primaryAsset,
                            displayAppName = app.appName,
                            installPolicy = policy,
                            releaseTag = latestVersion,
                            releaseId = target.releaseId,
                        ),
                    )

                    val orchestratorResult =
                        waitForOrchestratorReady(app.packageName) { progress ->
                            updateAppProgress(app.packageName, progress)
                        }
                    val downloaded =
                        when (orchestratorResult) {
                            is OrchestratorResult.Ready -> {
                                orchestratorResult
                            }

                            is OrchestratorResult.AlreadyInstalled -> {
                                updateAppState(app.packageName, UpdateState.Idle)
                                return@launch
                            }

                            is OrchestratorResult.Cancelled -> {
                                updateAppState(app.packageName, UpdateState.Idle)
                                return@launch
                            }

                            is OrchestratorResult.Failed -> {
                                if (target.fromStoredMatch) storedMatchFailures += app.packageName
                                updateAppState(
                                    app.packageName,
                                    UpdateState.Error(orchestratorResult.message ?: "Download failed"),
                                )
                                return@launch
                            }
                        }

                    val filePath = downloaded.filePath
                    val apkInfo =
                        installer.getApkInfoExtractor().extractPackageInfo(filePath)

                    val currentApp = installedAppsRepository.getAppByPackage(app.packageName)
                    if (currentApp != null) {
                        installedAppsRepository.updateApp(
                            currentApp.markDownloadedUpdate(
                                download = downloaded.download,
                                versionName = apkInfo?.versionName,
                                versionCode = apkInfo?.versionCode,
                            ),
                        )
                    } else {
                        markPendingUpdate(app.toDomain())
                    }

                    updateAppState(app.packageName, UpdateState.Installing)

                    val installOutcome =
                        try {
                            systemInstallSerializer.awaitFreeAndMarkPending(
                                app.packageName,
                                timeoutMs = if (waitForInstallGate) SystemInstallSerializer.DEFAULT_TIMEOUT_MS else 0L,
                            )
                            installer.install(filePath, ext)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            systemInstallSerializer.markCompleted(app.packageName)
                            installedAppsRepository.updatePendingStatus(app.packageName, false)
                            throw e
                        }

                    downloadOrchestrator.dismiss(app.packageName)
                    // A delegated install keeps its parked file: the card must offer Install until the
                    // system proves the new version landed, otherwise it silently reverts to Update.
                    if (installOutcome == InstallOutcome.COMPLETED) {
                        try {
                            installedAppsRepository.setPendingInstallFilePath(app.packageName, null)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (clearEx: Exception) {
                            logger.error("Failed to clear pending install file path: ${clearEx.message}")
                        }
                    }

                    updateAppState(app.packageName, UpdateState.Idle)

                    logger.debug("Launched installer for ${app.appName} $latestVersion, waiting for system confirmation")
                } catch (e: CancellationException) {
                    logger.debug("Update cancelled for ${app.packageName}")
                    cleanupUpdate(app.packageName, app.latestAssetName)
                    try {
                        installedAppsRepository.updatePendingStatus(app.packageName, false)
                    } catch (clearEx: Exception) {
                        logger.error("Failed to clear pending status on cancellation: ${clearEx.message}")
                    }
                    updateAppState(app.packageName, UpdateState.Idle)
                    throw e
                } catch (_: RateLimitException) {
                    logger.debug("Rate limited during update for ${app.packageName}")
                    try {
                        installedAppsRepository.updatePendingStatus(app.packageName, false)
                    } catch (clearEx: Exception) {
                        logger.error("Failed to clear pending status on rate limit: ${clearEx.message}")
                    }
                    updateAppState(app.packageName, UpdateState.Idle)
                    _events.send(
                        AppsEvent.ShowError(getString(Res.string.rate_limit_exceeded)),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: NoReleaseFoundException) {
                    reportMissingRelease(app, e)
                } catch (e: Exception) {
                    logger.error("Update failed for ${app.packageName}: ${e.message}")
                    cleanupUpdate(app.packageName, app.latestAssetName)
                    try {
                        installedAppsRepository.updatePendingStatus(app.packageName, false)
                    } catch (clearEx: Exception) {
                        logger.error("Failed to clear pending status on error: ${clearEx.message}")
                    }
                    updateAppState(
                        app.packageName,
                        UpdateState.Error(e.message ?: "Update failed"),
                    )
                    _events.send(
                        AppsEvent.ShowError(
                            getString(
                                Res.string.failed_to_update,
                                app.appName,
                                e.message ?: "",
                            ),
                        ),
                    )
                } finally {
                    activeUpdates.remove(app.packageName)
                }
            }

        activeUpdates[app.packageName] = job
    }

    private fun updateAllApps() {
        if (_state.value.isUpdatingAll) {
            logger.error("Update all already in progress")
            return
        }

        updateAllJob =
            viewModelScope.launch {
                try {
                    _state.update { it.copy(isUpdatingAll = true) }

                    val appsToUpdate =
                        _state.value.apps.filter {
                            it.installedApp.isUpdateAvailable &&
                                it.updateState !is UpdateState.Success
                        }

                    if (appsToUpdate.isEmpty()) {
                        _events.send(AppsEvent.ShowError(getString(Res.string.no_updates_available)))
                        return@launch
                    }

                    logger.debug("Starting update all for ${appsToUpdate.size} apps")

                    appsToUpdate.forEachIndexed { index, appItem ->
                        if (!isActive) {
                            logger.debug("Update all cancelled")
                            return@launch
                        }

                        _state.update {
                            it.copy(
                                updateAllProgress =
                                    UpdateAllProgress(
                                        current = index + 1,
                                        total = appsToUpdate.size,
                                        currentAppName = appItem.installedApp.appName,
                                    ),
                            )
                        }

                        logger.debug("Updating ${index + 1}/${appsToUpdate.size}: ${appItem.installedApp.appName}")

                        updateSingleApp(appItem.installedApp, waitForInstallGate = true)
                        activeUpdates[appItem.installedApp.packageName]?.join()

                        delay(1000.milliseconds)
                    }

                    logger.debug("Update all completed successfully")
                    _events.send(AppsEvent.ShowSuccess(getString(Res.string.all_apps_updated_successfully)))
                } catch (_: CancellationException) {
                    logger.debug("Update all cancelled")
                } catch (e: Exception) {
                    logger.error("Update all failed: ${e.message}")
                    _events.send(
                        AppsEvent.ShowError(
                            getString(
                                Res.string.update_all_failed,
                                e.toUserMessage(Res.string.error_unknown),
                            ),
                        ),
                    )
                } finally {
                    _state.update {
                        it.copy(
                            isUpdatingAll = false,
                            updateAllProgress = null,
                        )
                    }
                    updateAllJob = null
                }
            }
    }

    private fun runOrchestratorAction(
        what: String,
        key: String,
        block: suspend (String) -> Unit,
    ) {
        viewModelScope.launch {
            try {
                block(key)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.warn("$what failed for $key: ${t.message}")
            }
        }
    }

    private fun retryInProgressDownload(key: String) {
        if (activeUpdates.containsKey(key)) return
        val app =
            _state.value.apps
                .firstOrNull { it.installedApp.packageName == key }
                ?.installedApp
        when {
            app == null -> runOrchestratorAction("retry", key) { downloadOrchestrator.retry(it) }
            app.pendingInstallFilePath != null -> redownloadPendingApp(app)
            else -> updateSingleApp(app)
        }
    }

    private fun cancelAllUpdates() {
        updateAllJob?.cancel()
        updateAllJob = null

        activeUpdates.values.forEach { it.cancel() }
        activeUpdates.clear()

        viewModelScope.launch {
            _state.value.apps.forEach { appItem ->
                if (appItem.updateState != UpdateState.Idle &&
                    appItem.updateState != UpdateState.Success
                ) {
                    appItem.installedApp.latestAssetName?.let { assetName ->
                        cleanupUpdate(appItem.installedApp.packageName, assetName)
                    }
                    try {
                        downloadOrchestrator.discard(appItem.installedApp.packageName)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        logger.warn(
                            "cancelAllUpdates: orchestrator discard failed for " +
                                "${appItem.installedApp.packageName}: ${t.message}",
                        )
                    }
                    updateAppState(appItem.installedApp.packageName, UpdateState.Idle)
                }
            }
        }

        _state.update {
            it.copy(
                isUpdatingAll = false,
                updateAllProgress = null,
            )
        }
    }

    private fun updateAppState(
        packageName: String,
        state: UpdateState,
    ) {
        _state.update { currentState ->
            currentState.copy(
                apps =
                    currentState.apps
                        .map { appItem ->
                            if (appItem.installedApp.packageName == packageName) {
                                appItem.copy(
                                    updateState = state,
                                    downloadProgress =
                                        if (state is UpdateState.Downloading) {
                                            appItem.downloadProgress
                                        } else {
                                            null
                                        },
                                    error = if (state is UpdateState.Error) state.message else null,
                                    isBusy = computeIsBusy(appItem.installedApp.isPendingInstall, state),
                                )
                            } else {
                                appItem
                            }
                        }.toImmutableList(),
            )
        }

        filterApps()
    }

    private fun updateAppProgress(
        packageName: String,
        progress: Int?,
    ) {
        _state.update { currentState ->
            currentState.copy(
                apps =
                    currentState.apps
                        .map { appItem ->
                            if (appItem.installedApp.packageName == packageName) {
                                appItem.copy(downloadProgress = progress)
                            } else {
                                appItem
                            }
                        }.toImmutableList(),
                filteredApps =
                    currentState.filteredApps
                        .map { appItem ->
                            if (appItem.installedApp.packageName == packageName) {
                                appItem.copy(downloadProgress = progress)
                            } else {
                                appItem
                            }
                        }.toImmutableList(),
            )
        }
    }

    private fun observeOrchestratorDownloads() {
        viewModelScope.launch {
            downloadOrchestrator.downloads.collect { snapshot ->
                orchestratorSnapshot = snapshot
                try {
                    mirrorOrchestratorSnapshot(snapshot, getString(Res.string.download_failed))
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.warn("observeOrchestratorDownloads: mirroring failed: ${t.message}")
                }
            }
        }
    }

    private suspend fun reapplyOrchestratorStages() {
        orchestratedStages.clear()
        mirrorOrchestratorSnapshot(orchestratorSnapshot, getString(Res.string.download_failed))
    }

    private fun mirrorOrchestratorSnapshot(
        snapshot: Map<String, OrchestratedDownload>,
        failedFallback: String,
    ) {
        val knownPackages = _state.value.apps.mapTo(mutableSetOf<String>()) { it.installedApp.packageName }

        (orchestratedStages.keys - snapshot.keys).toList().forEach { packageName ->
            orchestratedStages.remove(packageName)
            if (!activeUpdates.containsKey(packageName)) {
                updateAppState(packageName, UpdateState.Idle)
            }
        }

        snapshot.forEach { (packageName, entry) ->
            if (packageName in knownPackages && !activeUpdates.containsKey(packageName)) {
                applyOrchestratorEntry(packageName, entry, failedFallback)
            }
        }

        updateInProgressState(snapshot, knownPackages)
    }

    private fun updateInProgressState(
        snapshot: Map<String, OrchestratedDownload>,
        knownPackages: Set<String>,
    ) {
        val transient = transientDownloads(snapshot, knownPackages).toImmutableList()
        val hidden = hiddenRowPackages(snapshot, knownPackages).toImmutableSet()
        _state.update { current ->
            if (current.inProgressDownloads == transient && current.hiddenRowPackages == hidden) {
                current
            } else {
                current.copy(inProgressDownloads = transient, hiddenRowPackages = hidden)
            }
        }
    }

    private fun applyOrchestratorEntry(
        packageName: String,
        entry: OrchestratedDownload,
        failedFallback: String,
    ) {
        val stageChanged = orchestratedStages.put(packageName, entry.stage) != entry.stage
        if (stageChanged) {
            updateAppState(
                packageName,
                mirroredUpdateState(entry.stage, entry.errorMessage, failedFallback),
            )
        }

        if (entry.stage.phase == DownloadStagePhase.Live) {
            updateAppProgress(packageName, entry.progressPercent)
        }
    }

    private suspend fun markPendingUpdate(app: InstalledApp) {
        installedAppsRepository.updatePendingStatus(app.packageName, true)
        logger.debug("Marked ${app.packageName} as pending install")
    }

    private sealed interface OrchestratorResult {
        data class Ready(
            val filePath: String,
            val download: OrchestratedDownload,
        ) : OrchestratorResult

        data object AlreadyInstalled : OrchestratorResult

        data object Cancelled : OrchestratorResult

        data class Failed(
            val message: String?,
        ) : OrchestratorResult
    }

    private suspend fun waitForOrchestratorReady(
        packageName: String,
        onProgress: (Int) -> Unit,
    ): OrchestratorResult {
        val terminal =
            downloadOrchestrator
                .observe(packageName)
                .onEach { entry ->
                    if (entry != null) {
                        entry.progressPercent?.let(onProgress)
                    }
                }.first { entry ->
                    entry == null ||
                        entry.stage == OrchestratorStage.AwaitingInstall ||
                        entry.stage == OrchestratorStage.Completed ||
                        entry.stage == OrchestratorStage.Cancelled ||
                        entry.stage == OrchestratorStage.Failed
                }
        return when {
            terminal == null -> {
                OrchestratorResult.Cancelled
            }

            terminal.stage == OrchestratorStage.AwaitingInstall -> {
                terminal.filePath?.let { OrchestratorResult.Ready(it, terminal) }
                    ?: OrchestratorResult.Failed("Downloaded file path missing")
            }

            terminal.stage == OrchestratorStage.Completed -> {
                OrchestratorResult.AlreadyInstalled
            }

            terminal.stage == OrchestratorStage.Failed -> {
                OrchestratorResult.Failed(terminal.errorMessage)
            }

            else -> {
                OrchestratorResult.Cancelled
            }
        }
    }

    private fun installPendingApp(app: InstalledAppUi) {
        if (activeUpdates.containsKey(app.packageName)) {
            logger.debug("Install already in progress for ${app.packageName}")
            return
        }
        if (app.pendingInstallFilePath?.let { !File(it).exists() } == true) {
            logger.debug("Parked file for ${app.packageName} is gone, downloading it again")
            redownloadPendingApp(app)
            return
        }
        viewModelScope.launch {
            try {
                installParked(app)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.error("Failed to install pending app ${app.packageName}: ${t.message}")
                updateAppState(
                    app.packageName,
                    UpdateState.Error(t.message ?: "Install failed"),
                )
            }
        }
    }

    private suspend fun installParked(app: InstalledAppUi) {
        updateAppState(app.packageName, UpdateState.Installing)
        val outcome = downloadOrchestrator.installPending(app.packageName)
        updateAppState(
            app.packageName,
            if (outcome == null) UpdateState.Error("Install failed") else UpdateState.Idle,
        )
    }

    private fun redownloadPendingApp(app: InstalledAppUi) {
        val job =
            viewModelScope.launch {
                try {
                    updateAppState(app.packageName, UpdateState.CheckingUpdate)
                    val target = resolveUpdateTarget(app)
                    logger.debug(
                        "Downloading ${app.packageName} again: ${target.tag} ${target.asset.name}, " +
                            "stored match: ${target.fromStoredMatch}",
                    )
                    installer.ensurePermissionsOrThrow(
                        target.asset.name
                            .substringAfterLast('.', "")
                            .lowercase(),
                    )

                    updateAppState(app.packageName, UpdateState.Downloading)
                    downloadOrchestrator.enqueue(
                        DownloadSpec(
                            packageName = app.packageName,
                            repoOwner = app.repoOwner,
                            repoName = app.repoName,
                            repoId = app.repoId,
                            sourceHost = app.sourceHost,
                            repoOwnerAvatarUrl = app.repoOwnerAvatarUrl,
                            repoDescription = app.repoDescription,
                            asset = target.asset,
                            displayAppName = app.appName,
                            installPolicy = InstallPolicy.InstallWhileForeground,
                            releaseTag = target.tag,
                            releaseId = target.releaseId,
                        ),
                    )
                    val result =
                        waitForOrchestratorReady(app.packageName) { progress ->
                            updateAppProgress(app.packageName, progress)
                        }
                    when (result) {
                        is OrchestratorResult.Ready -> {
                            installParked(app)
                        }

                        is OrchestratorResult.Failed -> {
                            if (target.fromStoredMatch) storedMatchFailures += app.packageName
                            updateAppState(
                                app.packageName,
                                UpdateState.Error(result.message ?: "Download failed"),
                            )
                        }

                        else -> {
                            updateAppState(app.packageName, UpdateState.Idle)
                        }
                    }
                } catch (e: CancellationException) {
                    updateAppState(app.packageName, UpdateState.Idle)
                    throw e
                } catch (_: RateLimitException) {
                    updateAppState(app.packageName, UpdateState.Idle)
                    _events.send(AppsEvent.ShowError(getString(Res.string.rate_limit_exceeded)))
                } catch (e: NoReleaseFoundException) {
                    reportMissingRelease(app, e)
                } catch (e: Exception) {
                    logger.error("Downloading ${app.packageName} again failed: ${e.message}")
                    updateAppState(app.packageName, UpdateState.Error(e.message ?: "Download failed"))
                } finally {
                    activeUpdates.remove(app.packageName)
                }
            }
        activeUpdates[app.packageName] = job
    }

    private fun discardPendingInstall(app: InstalledAppUi) {
        viewModelScope.launch {
            try {
                downloadOrchestrator.discard(app.packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.warn("discardPendingInstall: orchestrator discard failed: ${t.message}")
            }

            app.pendingInstallFilePath?.let { path ->
                runCatching { File(path).takeIf { it.exists() }?.delete() }
                    .onFailure {
                        logger.warn(
                            "discardPendingInstall: failed to delete parked file: ${it.message}",
                        )
                    }
            }
            try {
                installedAppsRepository.deleteInstalledApp(app.packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.error(
                    "discardPendingInstall: row delete failed for ${app.packageName}: ${t.message}",
                )
                _events.send(
                    AppsEvent.ShowError(
                        getString(
                            Res.string.failed_to_discard_pending,
                            app.appName,
                        ),
                    ),
                )
            }
        }
    }

    private suspend fun cleanupUpdate(
        packageName: String,
        assetName: String?,
    ) {
        try {
            if (assetName != null) {
                val deleted = downloader.cancelDownload(assetName)
                logger.debug("Cleanup for $packageName - file deleted: $deleted")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Cleanup failed for $packageName: ${e.message}")
        }
    }

    private var smartMatchJob: Job? = null

    private fun startSmartMatch(app: zed.rainxch.apps.presentation.model.DeviceAppUi) {
        smartMatchJob?.cancel()
        _state.update {
            it.copy(
                selectedDeviceApp = app,
                linkStep = LinkStep.SmartMatch,
                linkSearchLoading = true,
                linkSuggestions = persistentListOf(),
                linkSearchError = null,
                repoUrl = "",
                repoValidationError = null,
                fetchedRepoInfo = null,
            )
        }
        smartMatchJob =
            viewModelScope.launch {
                try {
                    val candidate =
                        zed.rainxch.core.domain.system.ExternalAppCandidate(
                            packageName = app.packageName,
                            appLabel = app.appName,
                            versionName = app.versionName,
                            versionCode = app.versionCode,
                            signingFingerprint = app.signingFingerprint,
                            installerKind = zed.rainxch.core.domain.system.InstallerKind.UNKNOWN,
                            manifestHint = null,
                            firstSeenAt =
                                kotlin.time.Clock.System
                                    .now()
                                    .toEpochMilliseconds(),
                        )
                    val results = externalImportRepository.resolveMatches(listOf(candidate))
                    val suggestions =
                        results
                            .firstOrNull()
                            ?.suggestions
                            ?.sortedByDescending { it.confidence }
                            ?.take(8)
                            .orEmpty()
                            .toImmutableList()
                    _state.update {
                        it.copy(
                            linkSearchLoading = false,
                            linkSuggestions = suggestions,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn("Smart match failed for ${app.packageName}: ${e.message}")
                    _state.update {
                        it.copy(
                            linkSearchLoading = false,
                            linkSearchError = e.message ?: "search failed",
                        )
                    }
                }
            }
    }

    private fun openLinkSheet() {
        viewModelScope.launch {
            _state.update {
                it.copy(
                    showLinkSheet = true,
                    linkStep = LinkStep.PickApp,
                    deviceApps = persistentListOf(),
                    deviceAppSearchQuery = "",
                    selectedDeviceApp = null,
                    repoUrl = "",
                    repoValidationError = null,
                    fetchedRepoInfo = null,
                    linkSuggestions = persistentListOf(),
                    linkSearchError = null,
                    linkSearchLoading = false,
                )
            }

            try {
                val trackedPackages = appsRepository.getTrackedPackageNames()
                val deviceApps =
                    appsRepository
                        .getDeviceApps()
                        .filter { it.packageName !in trackedPackages }
                        .map { it.toUi() }
                        .toImmutableList()

                _state.update { it.copy(deviceApps = deviceApps) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to load device apps: ${e.message}")
                _events.send(AppsEvent.ShowError(getString(Res.string.failed_to_load_apps)))
            }
        }
    }

    private fun dismissLinkSheet() {
        smartMatchJob?.cancel()
        smartMatchJob = null
        _state.update {
            it.copy(
                showLinkSheet = false,
                linkStep = LinkStep.PickApp,
                deviceApps = persistentListOf(),
                deviceAppSearchQuery = "",
                selectedDeviceApp = null,
                repoUrl = "",
                repoValidationError = null,
                linkValidationStatus = null,
                linkInstallableAssets = persistentListOf(),
                linkSelectedAsset = null,
                linkDownloadProgress = null,
                fetchedRepoInfo = null,
                isValidatingRepo = false,
                linkAssetFilter = "",
                linkAssetFilterError = null,
                linkFallbackToOlder = false,
                linkSuggestions = persistentListOf(),
                linkSearchError = null,
                linkSearchLoading = false,
            )
        }
    }

    private fun onLinkAssetFilterChanged(value: String) {
        val parseResult = AssetFilter.parse(value)
        val error =
            parseResult?.exceptionOrNull()?.let { _ ->

                "invalid"
            }
        _state.update {
            it.copy(
                linkAssetFilter = value,
                linkAssetFilterError = error,
            )
        }
    }

    private fun suggestFilterForLink(
        deviceAppName: String,
        packageName: String,
        firstAssetName: String?,
    ): String? {
        val state = _state.value
        val assets = state.linkInstallableAssets

        fun tryCandidate(rawToken: String): String? {
            if (rawToken.length < 3) return null
            val escaped = Regex.escape(rawToken)
            val regex =
                runCatching { Regex(escaped, RegexOption.IGNORE_CASE) }.getOrNull()
                    ?: return null
            return if (assets.any { regex.containsMatchIn(it.name) }) escaped else null
        }

        val packageTail = packageName.substringAfterLast('.').lowercase()
        tryCandidate(packageTail)?.let { return it }

        deviceAppName
            .split(' ', '-', '_')
            .map { it.lowercase().trim() }
            .forEach { token ->
                tryCandidate(token)?.let { return it }
            }

        return firstAssetName?.let { AssetFilter.suggestFromAssetName(it) }
    }

    private fun validateAndLinkRepo() {
        val selectedApp = _state.value.selectedDeviceApp ?: return
        val url = _state.value.repoUrl.trim()

        viewModelScope.launch {
            val customHosts =
                runCatching {
                    tweaksRepository.getCustomForgeHosts().first()
                }.getOrElse { emptySet() }
            val parsedRef =
                zed.rainxch.core.domain.utils.RepositoryUrlParser
                    .parse(url, customHosts)
            if (parsedRef == null) {
                _state.update { it.copy(repoValidationError = getString(Res.string.invalid_github_url)) }
                return@launch
            }

            val owner = parsedRef.owner
            val repo = parsedRef.repo
            val sourceHost: String? =
                when (val src = parsedRef.source) {
                    zed.rainxch.core.domain.model.repository.RepositorySource.GitHub -> null
                    is zed.rainxch.core.domain.model.repository.RepositorySource.Forgejo -> src.host
                }
            _state.update {
                it.copy(
                    isValidatingRepo = true,
                    repoValidationError = null,
                    linkValidationStatus = null,
                )
            }

            try {
                _state.update { it.copy(linkValidationStatus = getString(Res.string.validating_repo)) }

                val repoInfo = appsRepository.fetchRepoInfo(owner, repo, sourceHost)
                if (repoInfo == null) {
                    _state.update {
                        it.copy(
                            isValidatingRepo = false,
                            linkValidationStatus = null,
                            repoValidationError = getString(Res.string.repo_not_found, owner, repo),
                        )
                    }
                    return@launch
                }

                _state.update {
                    it.copy(
                        fetchedRepoInfo = repoInfo.toUi(),
                        linkSourceHost = sourceHost,
                        linkValidationStatus = getString(Res.string.checking_release),
                    )
                }

                val latestRelease =
                    try {
                        appsRepository.getLatestRelease(owner, repo, sourceHost = sourceHost)
                    } catch (e: RateLimitException) {
                        throw e
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.debug("Could not fetch release for validation: ${e.message}")
                        return@launch
                    }

                if (latestRelease == null) {
                    appsRepository.linkAppToRepo(selectedApp.toDomain(), repoInfo, sourceHost = sourceHost)
                    _state.update {
                        it.copy(
                            isValidatingRepo = false,
                            linkValidationStatus = null,
                            showLinkSheet = false,
                        )
                    }
                    _events.send(
                        AppsEvent.ShowSuccess(
                            getString(
                                Res.string.app_linked_success,
                                selectedApp.appName,
                                repoInfo.owner,
                                repoInfo.name,
                            ),
                        ),
                    )
                    return@launch
                }

                val installableAssets =
                    latestRelease
                        .assets
                        .filter { installer.isAssetInstallable(it.name) }
                        .map { it.toUi() }
                        .toImmutableList()
                if (installableAssets.isEmpty()) {
                    appsRepository.linkAppToRepo(selectedApp.toDomain(), repoInfo, sourceHost = sourceHost)
                    _state.update {
                        it.copy(
                            isValidatingRepo = false,
                            linkValidationStatus = null,
                            showLinkSheet = false,
                        )
                    }
                    _events.send(
                        AppsEvent.ShowSuccess(
                            getString(
                                Res.string.app_linked_success,
                                selectedApp.appName,
                                repoInfo.owner,
                                repoInfo.name,
                            ),
                        ),
                    )
                    return@launch
                }

                val suggestedFilter =
                    suggestFilterForLink(
                        deviceAppName = selectedApp.appName,
                        packageName = selectedApp.packageName,
                        firstAssetName = installableAssets.firstOrNull()?.name,
                    )

                _state.update {
                    it.copy(
                        isValidatingRepo = false,
                        linkValidationStatus = null,
                        linkStep = LinkStep.PickAsset,
                        linkInstallableAssets = installableAssets,
                        linkAssetsReleaseTag = latestRelease.tagName,
                        linkAssetFilter = suggestedFilter.orEmpty(),
                        linkAssetFilterError = null,
                        linkFallbackToOlder = false,
                    )
                }
            } catch (_: RateLimitException) {
                _state.update {
                    it.copy(
                        isValidatingRepo = false,
                        linkValidationStatus = null,
                        repoValidationError = getString(Res.string.rate_limit_try_again),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to link app: ${e.message}")
                _state.update {
                    it.copy(
                        isValidatingRepo = false,
                        linkValidationStatus = null,
                        repoValidationError = getString(Res.string.failed_to_link, e.message ?: ""),
                    )
                }
            }
        }
    }

    private fun validateWithAsset(asset: GithubAssetUi) {
        val selectedApp = _state.value.selectedDeviceApp ?: return
        val repoInfo = _state.value.fetchedRepoInfo ?: return
        val siblingCount = _state.value.linkInstallableAssets.size
        val pickedReleaseTag = _state.value.linkAssetsReleaseTag
        val pickedIndex =
            _state.value.linkInstallableAssets
                .indexOfFirst { it.id == asset.id }
                .takeIf { it >= 0 }
        val assetFilterRegex = _state.value.linkAssetFilter.takeIf { it.isNotBlank() }
        val fallbackToOlder = _state.value.linkFallbackToOlder

        viewModelScope.launch {
            _state.update {
                it.copy(
                    linkSelectedAsset = asset,
                    linkDownloadProgress = null,
                    linkValidationStatus = null,
                    repoValidationError = null,
                )
            }
            try {
                appsRepository.linkAppToRepo(
                    deviceApp = selectedApp.toDomain(),
                    repoInfo = repoInfo.toDomain(),
                    assetFilterRegex = assetFilterRegex,
                    fallbackToOlderReleases = fallbackToOlder,
                    pickedAssetName = asset.name,
                    pickedAssetSiblingCount = siblingCount,
                    pickedAssetReleaseTag = pickedReleaseTag,
                    pickedAssetIndex = pickedIndex,
                    sourceHost = _state.value.linkSourceHost,
                )
                _state.update {
                    it.copy(
                        linkDownloadProgress = null,
                        linkValidationStatus = null,
                        showLinkSheet = false,
                    )
                }
                _events.send(
                    AppsEvent.ShowSuccess(
                        getString(
                            Res.string.app_linked_success,
                            selectedApp.appName,
                            repoInfo.owner,
                            repoInfo.name,
                        ),
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to link app: ${e.message}")
                _state.update {
                    it.copy(
                        linkDownloadProgress = null,
                        linkValidationStatus = null,
                        repoValidationError = getString(Res.string.failed_to_link, e.message ?: ""),
                    )
                }
            }
        }
    }

    private fun parseGithubUrl(input: String): Pair<String, String>? {
        val normalized =
            input
                .trim()
                .removePrefix("https://")
                .removePrefix("http://")
                .removePrefix("www.")
                .substringBefore("?")
                .substringBefore("#")
                .removeSuffix("/")

        val parts = normalized.split("/")
        if (parts.size < 3) return null
        if (!parts[0].equals("github.com", ignoreCase = true)) return null

        val owner = parts[1]
        val repo = parts[2]

        if (owner.isBlank() || repo.isBlank()) return null
        if (owner.length > 39 || repo.length > 100) return null

        return owner to repo
    }

    private fun exportApps() {
        viewModelScope.launch {
            _state.update { it.copy(isExporting = true) }
            try {
                val json = appsRepository.exportApps()
                val fileName = "github-store-apps-${System.currentTimeMillis()}.json"
                shareManager.shareFile(fileName, json)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Export failed: ${e.message}")
                _events.send(
                    AppsEvent.ShowError(
                        getString(
                            Res.string.export_failed,
                            e.message ?: "",
                        ),
                    ),
                )
            } finally {
                _state.update { it.copy(isExporting = false) }
            }
        }
    }

    private fun importAppsFromFile() {
        shareManager.pickFile("application/json") { content ->
            if (content != null) {
                viewModelScope.launch {
                    importApps(content)
                }
            }
        }
    }

    private suspend fun importApps(json: String) {
        _state.update { it.copy(isImporting = true) }
        try {
            val result = appsRepository.importApps(json)
            _state.update { it.copy(importSummary = result) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Import failed: ${e.message}")
            _events.send(AppsEvent.ShowError(getString(Res.string.import_failed, e.message ?: "")))
        } finally {
            _state.update { it.copy(isImporting = false) }
        }
    }

    private fun exportObtainium() {
        viewModelScope.launch {
            _state.update { it.copy(isExporting = true) }
            try {
                val json = appsRepository.exportObtainium()
                val fileName = "github-store-obtainium-${System.currentTimeMillis()}.json"
                shareManager.shareFile(fileName, json)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Obtainium export failed: ${e.message}")
                _events.send(
                    AppsEvent.ShowError(
                        getString(Res.string.export_failed, e.message ?: ""),
                    ),
                )
            } finally {
                _state.update { it.copy(isExporting = false) }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()

        updateAllJob?.cancel()
        val packageNames = activeUpdates.keys.toList()
        activeUpdates.values.forEach { it.cancel() }

        appScope.launch {
            for (packageName in packageNames) {
                try {
                    downloadOrchestrator.downgradeToDeferred(packageName)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.error("Failed to downgrade orchestrator for $packageName: ${t.message}")
                }
            }
        }
    }
}
