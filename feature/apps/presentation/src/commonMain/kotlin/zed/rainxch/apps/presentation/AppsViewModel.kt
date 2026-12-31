package zed.rainxch.apps.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import zed.rainxch.apps.domain.repository.AppsRepository
import zed.rainxch.apps.presentation.mappers.AppsListDeriver
import zed.rainxch.apps.presentation.mappers.VersionedAppsDerivedOutput
import zed.rainxch.apps.presentation.mappers.computeIsBusy
import zed.rainxch.apps.presentation.mappers.toAppItem
import zed.rainxch.apps.presentation.mappers.toDerivationInput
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
import zed.rainxch.apps.presentation.res.apps_remove_from_library_failure
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.installation.ApkInstallDecision
import zed.rainxch.core.domain.model.installation.ApkInstallGate
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.InstallerType
import zed.rainxch.core.domain.model.installation.PendingInstallResolution
import zed.rainxch.core.domain.model.installation.UpdateMismatch
import zed.rainxch.core.domain.model.installation.clearInstall
import zed.rainxch.core.domain.model.installation.isReallyInstalled
import zed.rainxch.core.domain.model.installation.mismatchWith
import zed.rainxch.core.domain.model.reviews.RepoRating
import zed.rainxch.core.domain.model.reviews.ReviewTarget
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.ExternalMatchSessionStatus
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.ReviewsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.repository.settlePendingInstall
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.UpdateSummary
import zed.rainxch.core.domain.scheduling.UpdateTasks
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.DownloadStagePhase
import zed.rainxch.core.domain.system.InstallFailedException
import zed.rainxch.core.domain.system.InstallFailureReason
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.SystemInstallReconcileOutcome
import zed.rainxch.core.domain.system.SystemInstallReconciler
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.system.installFailureReason
import zed.rainxch.core.domain.system.phase
import zed.rainxch.core.domain.update.UpdateAdvisory
import zed.rainxch.core.domain.use_cases.RemovedLibraryApp
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import zed.rainxch.core.domain.use_cases.removeFromLibrary
import zed.rainxch.core.domain.use_cases.undoRemoveFromLibrary
import zed.rainxch.core.domain.utils.AssetFileName
import zed.rainxch.core.domain.utils.AssetFilter
import zed.rainxch.core.domain.utils.AssetVariant
import zed.rainxch.core.presentation.utils.CoalescedProgressDispatcher
import zed.rainxch.core.presentation.utils.DEFAULT_PROGRESS_COALESCE_WINDOW_MS
import zed.rainxch.core.presentation.utils.TimeZoneChangeSignal
import zed.rainxch.core.presentation.utils.downloadFailureResource
import zed.rainxch.core.presentation.utils.formatFileSize
import zed.rainxch.core.presentation.utils.messageResource
import zed.rainxch.core.presentation.utils.toLoadErrorMessage
import zed.rainxch.githubstore.core.presentation.res.*
import java.io.File
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import zed.rainxch.apps.presentation.res.Res as AppsRes
import zed.rainxch.core.domain.system.DownloadStage as OrchestratorStage

@Suppress("LongParameterList")
class AppsViewModel(
    private val appsRepository: AppsRepository,
    private val installer: Installer,
    private val downloader: Downloader,
    private val installedAppsRepository: InstalledAppsRepository,
    private val updateTasks: UpdateTasks,
    private val syncInstalledAppsUseCase: SyncInstalledAppsUseCase,
    private val logger: KomiStoreLogger,
    private val shareManager: ShareManager,
    private val tweaksRepository: TweaksRepository,
    private val downloadOrchestrator: DownloadOrchestrator,
    private val externalImportRepository: ExternalImportRepository,
    private val systemInstallSerializer: SystemInstallSerializer,
    private val reviewsRepository: ReviewsRepository,
    private val appScope: CoroutineScope,
    private val autoUpdateCheckController: AppsAutoUpdateCheckController? = null,
    private val systemInstallReconciler: SystemInstallReconciler? = null,
    private val packageMonitor: PackageMonitor? = null,
) : ViewModel() {
    internal constructor(
        appsRepository: AppsRepository,
        installer: Installer,
        downloader: Downloader,
        installedAppsRepository: InstalledAppsRepository,
        updateTasks: UpdateTasks,
        syncInstalledAppsUseCase: SyncInstalledAppsUseCase,
        logger: KomiStoreLogger,
        shareManager: ShareManager,
        tweaksRepository: TweaksRepository,
        downloadOrchestrator: DownloadOrchestrator,
        externalImportRepository: ExternalImportRepository,
        systemInstallSerializer: SystemInstallSerializer,
        reviewsRepository: ReviewsRepository,
        appScope: CoroutineScope,
        derivationDispatcher: CoroutineDispatcher = Dispatchers.Default,
        listDeriver: AppsListDeriver = AppsListDeriver(),
        progressCoalesceWindowMs: Long = DEFAULT_PROGRESS_COALESCE_WINDOW_MS,
        autoUpdateCheckController: AppsAutoUpdateCheckController? = null,
        systemInstallReconciler: SystemInstallReconciler? = null,
        packageMonitor: PackageMonitor? = null,
    ) : this(
        appsRepository = appsRepository,
        installer = installer,
        downloader = downloader,
        installedAppsRepository = installedAppsRepository,
        updateTasks = updateTasks,
        syncInstalledAppsUseCase = syncInstalledAppsUseCase,
        logger = logger,
        shareManager = shareManager,
        tweaksRepository = tweaksRepository,
        downloadOrchestrator = downloadOrchestrator,
        externalImportRepository = externalImportRepository,
        systemInstallSerializer = systemInstallSerializer,
        reviewsRepository = reviewsRepository,
        appScope = appScope,
        autoUpdateCheckController = autoUpdateCheckController,
        systemInstallReconciler = systemInstallReconciler,
        packageMonitor = packageMonitor,
    ) {
        this.derivationDispatcher = derivationDispatcher
        this.listDeriver = listDeriver
        this.progressCoalesceWindowMs = progressCoalesceWindowMs
    }

    private var derivationDispatcher: CoroutineDispatcher = Dispatchers.Default
    private var listDeriver: AppsListDeriver = AppsListDeriver()
    private var progressCoalesceWindowMs: Long = DEFAULT_PROGRESS_COALESCE_WINDOW_MS

    companion object {
        private const val BANNER_THRESHOLD = 1
        private const val RATINGS_RETRY_MS = 5 * 60 * 1000L
        private const val DEFAULT_DOWNLOAD_FAILED_MESSAGE = "Download failed"
    }

    private var hasLoadedInitialData = false
    private val activeUpdates = mutableMapOf<String, Job>()
    private val storedMatchFailures = mutableSetOf<String>()
    private var updateAllJob: Job? = null
    private var updateCheckCooldownState = AppsUpdateCheckPolicy.CooldownState()

    @Volatile
    private var localBannerDismissedAtCount: Int = 0

    private var advancedPreviewJob: Job? = null

    private var ratingsByRepo: Map<Long, RepoRating> = emptyMap()
    private var ratedTargets: Set<ReviewTarget> = emptySet()
    private var ratingsFailedAt: Long? = null
    private var ratingsJob: Job? = null

    private var orchestratorSnapshot: Map<String, OrchestratedDownload> = emptyMap()

    private val progressDispatcher by lazy {
        CoalescedProgressDispatcher<String, Int>(
            scope = viewModelScope,
            windowMs = progressCoalesceWindowMs,
        )
    }

    private val initialSyncInFlight = MutableStateFlow(true)
    private val recheckPendingPackages = MutableStateFlow<Map<String, Long>>(emptyMap())

    private val _state = MutableStateFlow(AppsState(isLoading = true))

    @OptIn(ExperimentalCoroutinesApi::class)
    private val derivedStateFlow =
        _state
            .map { it.toDerivationInput() }
            .distinctUntilChanged()
            .mapLatest { input ->
                withContext(derivationDispatcher) {
                    VersionedAppsDerivedOutput(
                        input = input,
                        output = listDeriver.derive(input),
                    )
                }
            }

    val state by lazy {
        combine(_state, derivedStateFlow, progressDispatcher.values) { base, derived, progress ->
            listDeriver.reconcileAndApplyProgress(base, derived, progress)
        }.onStart {
            if (!hasLoadedInitialData) {
                loadApps()
                observePendingExternalImports()
                hasLoadedInitialData = true
            }
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = AppsState(isLoading = true),
        )
    }

    init {
        observeOrchestratorDownloads()
        observeAutoUpdateCheckState()
        observeSmartMatchSession()
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private fun observeSmartMatchSession() {
        val sessionFlow =
            runCatching { externalImportRepository.matchSession }.getOrNull() ?: return
        viewModelScope.launch {
            sessionFlow.collect { session ->
                val selected = _state.value.selectedDeviceApp ?: return@collect
                val inSession = session.candidates.any { it.packageName == selected.packageName }
                if (!inSession &&
                    session.status != ExternalMatchSessionStatus.IDLE &&
                    session.status != ExternalMatchSessionStatus.CLOSED
                ) {
                    return@collect
                }
                when (session.status) {
                    ExternalMatchSessionStatus.RUNNING -> {
                        if (inSession) {
                            _state.update {
                                it.copy(
                                    linkSearchLoading = true,
                                    linkWaitingForNetwork = false,
                                    linkSearchError = null,
                                )
                            }
                        }
                    }

                    ExternalMatchSessionStatus.WAITING_FOR_NETWORK -> {
                        if (inSession) {
                            val suggestions =
                                session.results
                                    .firstOrNull { it.packageName == selected.packageName }
                                    ?.suggestions
                                    ?.sortedByDescending { it.confidence }
                                    ?.take(8)
                                    ?.toImmutableList()
                            _state.update {
                                it.copy(
                                    linkSearchLoading = false,
                                    linkWaitingForNetwork = true,
                                    linkSearchError = null,
                                    linkSuggestions = suggestions ?: it.linkSuggestions,
                                )
                            }
                        }
                    }

                    ExternalMatchSessionStatus.COMPLETED,
                    ExternalMatchSessionStatus.CLOSED,
                    -> {
                        if (inSession || session.candidates.isEmpty()) {
                            _state.update {
                                it.copy(
                                    linkWaitingForNetwork = false,
                                    linkSearchLoading = false,
                                )
                            }
                        }
                    }

                    ExternalMatchSessionStatus.IDLE -> {
                        if (session.candidates.isEmpty()) {
                            _state.update {
                                if (it.linkWaitingForNetwork || it.linkSearchLoading) {
                                    it.copy(
                                        linkWaitingForNetwork = false,
                                        linkSearchLoading = false,
                                    )
                                } else {
                                    it
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun observeAutoUpdateCheckState() {
        val controller = autoUpdateCheckController ?: return
        viewModelScope.launch {
            controller.state.collect { status ->
                _state.update { current ->
                    current.copy(
                        isCheckingForUpdates = status.isCheckingForUpdates,
                        lastCheckedTimestamp = status.lastCheckedTimestamp ?: current.lastCheckedTimestamp,
                    )
                }
            }
        }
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

    private fun runInitialInstalledAppsSync() {
        viewModelScope.launch {
            try {
                val syncResult = syncInstalledAppsUseCase()
                if (syncResult.isFailure) {
                    logger.error("Sync had issues but continuing: ${syncResult.exceptionOrNull()?.message}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Initial sync failed: ${e.message}")
            } finally {
                initialSyncInFlight.value = false
            }
        }
    }

    private fun loadApps() {
        autoUpdateCheckController?.onLibraryEntered()
        runInitialInstalledAppsSync()
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true) }

            try {
                combine(
                    appsRepository.getApps(),
                    tweaksRepository.getAppsSortRule(),
                    initialSyncInFlight,
                    TimeZoneChangeSignal.revision,
                    recheckPendingPackages,
                ) { apps, sortStored, syncInFlight, _, pendingRechecks ->
                    AppsFeedSnapshot(apps, AppSortRule.fromName(sortStored), syncInFlight, pendingRechecks)
                }.collect { snapshot ->
                    val apps = snapshot.apps
                    val sortRule = snapshot.sortRule
                    val syncInFlight = snapshot.syncInFlight
                    val pendingRechecks =
                        apps
                            .filter { it.lastCheckedAt < (snapshot.pendingRechecks[it.packageName] ?: Long.MIN_VALUE) }
                            .map { it.packageName }
                            .toSet()
                    val existingByPkg = _state.value.apps.associateBy { it.installedApp.packageName }
                    val appItems =
                        apps
                            .map { domainApp ->
                                val app = domainApp.toUi()
                                val existing = existingByPkg[app.packageName]
                                app.toAppItem(
                                    updateState = existing?.updateState ?: UpdateState.Idle,
                                    downloadProgress = existing?.downloadProgress,
                                    error = existing?.error,
                                    isRecheckPending = app.packageName in pendingRechecks,
                                )
                            }.toImmutableList()

                    _state.update {
                        it.copy(
                            apps = appItems.map { item -> item.withRating(ratingsByRepo[item.installedApp.repoId]) }.toImmutableList(),
                            sortRule = sortRule,
                            isLoading = apps.isEmpty() && syncInFlight,
                            updateAllButtonEnabled = appItems.any { item -> item.installedApp.hasActualUpdate },
                            recheckPendingPackages = pendingRechecks.toImmutableSet(),
                        )
                    }

                    syncAppsWithOrchestratorSnapshot(orchestratorSnapshot, resolveDownloadFailedFallback())
                    refreshRatings(apps)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to load apps: ${e.message}")
                _state.update { it.copy(isLoading = false) }
            }
        }
    }

    private fun onHostResumed() {
        autoUpdateCheckController?.onLibraryEntered()
        reconcileSystemInstallUi()
    }

    private fun reconcileSystemInstallUi() {
        val reconciler = systemInstallReconciler ?: return
        appScope.launch {
            try {
                val result = reconciler.reconcilePendingSystemInstalls()
                orchestratorSnapshot = downloadOrchestrator.downloads.value
                syncAppsWithOrchestratorSnapshot(orchestratorSnapshot)
                result.items
                    .filter { it.outcome != SystemInstallReconcileOutcome.STILL_PENDING }
                    .forEach { item ->
                        val row = _state.value.apps.firstOrNull { it.installedApp.packageName == item.packageName }
                        if (row?.updateState is UpdateState.Installing || row?.updateState is UpdateState.Downloading) {
                            updateAppState(item.packageName, UpdateState.Idle)
                        }
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("System-install reconciliation failed: ${e.message}")
            }
        }
    }

    // Library rows don't come from catalog responses, so their stars come from one summaries call, made
    // again only when the set of repos changes. A failed call leaves the rows without stars; it's tried
    // again on a change after a few minutes, not on every database write that follows.
    private fun refreshRatings(apps: List<InstalledApp>) {
        val targets = apps.associate { it.repoId to ReviewTarget(owner = it.repoOwner, name = it.repoName, host = it.sourceHost) }
        val wanted = targets.values.toSet()
        val retryDue = ratingsFailedAt?.let { Clock.System.now().toEpochMilliseconds() - it > RATINGS_RETRY_MS } ?: false
        if (wanted == ratedTargets && !retryDue) return
        ratedTargets = wanted
        ratingsFailedAt = null
        ratingsJob?.cancel()
        ratingsJob =
            viewModelScope.launch(RequestResidencyElement(RequestResidency.BackgroundResident)) {
                reviewsRepository
                    .getSummaries(wanted.toList())
                    .onSuccess { byTarget ->
                        ratingsByRepo = targets.mapNotNull { (repoId, target) -> byTarget[target]?.let { repoId to it } }.toMap()
                        _state.update { st ->
                            st.copy(
                                apps = st.apps.map { it.withRating(ratingsByRepo[it.installedApp.repoId]) }.toImmutableList(),
                            )
                        }
                    }.onFailure { ratingsFailedAt = Clock.System.now().toEpochMilliseconds() }
            }
    }

    private fun AppItem.withRating(rating: RepoRating?): AppItem = copy(ratingAverage = rating?.average, ratingCount = rating?.count ?: 0)

    private fun checkAllForUpdates(userInitiated: Boolean) {
        viewModelScope.launch {
            _state.update { it.copy(isCheckingForUpdates = true) }
            try {
                syncInstalledAppsUseCase()
                val demand =
                    if (userInitiated) TaskDemand.ForegroundNeeded else TaskDemand.NormalProgress
                val outcome = updateTasks.checkAll(demand = demand, userInitiated = userInitiated).await()
                val completedAt = Clock.System.now().toEpochMilliseconds()
                val settlement = AppsUpdateCheckPolicy.settleOutcome(outcome, completedAt, updateCheckCooldownState)
                updateCheckCooldownState = settlement.cooldownState
                when (outcome) {
                    is TaskOutcome.Completed -> {
                        val summary = outcome.value
                        if (summary.failed == 0) {
                            recheckPendingPackages.value = emptyMap()
                        }
                        logger.info(
                            "Library update check: ${summary.total} checked, ${summary.updated} updates, " +
                                "${summary.failed} failed, ${summary.cancelled} cancelled",
                        )
                    }

                    is TaskOutcome.Failed -> {
                        logger.warn("Library update check failed: ${outcome.error.reasonCode}")
                    }

                    TaskOutcome.Cancelled -> {
                        logger.info("Library update check cancelled")
                    }
                }
                if (userInitiated) reportBlockedCheck(outcome)
                settlement.updatedLastCheckedTimestamp?.let { ts ->
                    _state.update { it.copy(lastCheckedTimestamp = ts) }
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
                val outcome =
                    updateTasks
                        .checkAll(demand = TaskDemand.ForegroundNeeded, userInitiated = true)
                        .await()
                val completedAt = Clock.System.now().toEpochMilliseconds()
                val settlement = AppsUpdateCheckPolicy.settleOutcome(outcome, completedAt, updateCheckCooldownState)
                updateCheckCooldownState = settlement.cooldownState
                when (outcome) {
                    is TaskOutcome.Completed -> {
                        val summary = outcome.value
                        if (summary.failed == 0) {
                            recheckPendingPackages.value = emptyMap()
                        }
                        logger.info(
                            "Library refresh: ${summary.total} checked, ${summary.updated} updates, " +
                                "${summary.failed} failed, ${summary.cancelled} cancelled",
                        )
                    }

                    is TaskOutcome.Failed -> {
                        logger.warn("Refresh failed: ${outcome.error.reasonCode}")
                    }

                    TaskOutcome.Cancelled -> {
                        logger.info("Refresh cancelled")
                    }
                }
                reportBlockedCheck(outcome)
                settlement.updatedLastCheckedTimestamp?.let { ts ->
                    _state.update { it.copy(lastCheckedTimestamp = ts) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Refresh failed: ${e.message}")
            } finally {
                _state.update { it.copy(isRefreshing = false) }
            }
        }
    }

    private suspend fun reportBlockedCheck(outcome: TaskOutcome<UpdateSummary>) {
        val message =
            when (AppsUpdateCheckPolicy.blockedReason(outcome)) {
                FailureCode.NetworkUnreachable -> Res.string.reviews_error_network
                FailureCode.CooldownActive -> Res.string.gateway_cooldown_active_message_short
                else -> return
            }
        _events.send(AppsEvent.ShowError(getString(message)))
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
            }

            is AppsAction.OnSortRuleSelected -> {
                _state.update {
                    it.copy(sortRule = action.sortRule)
                }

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

            is AppsAction.OnRemoveFromLibrary -> {
                _state.update { it.copy(appPendingRemoveFromLibrary = action.app) }
            }

            is AppsAction.OnConfirmRemoveFromLibrary -> {
                _state.update { it.copy(appPendingRemoveFromLibrary = null) }
                removeFromLibrary(action.app)
            }

            AppsAction.OnDismissRemoveFromLibraryDialog -> {
                _state.update { it.copy(appPendingRemoveFromLibrary = null) }
            }

            is AppsAction.OnUndoRemoveFromLibrary -> {
                undoRemoveFromLibrary(action.removed)
            }

            is AppsAction.OnShowAheadWarning -> {
                _state.update { it.copy(appAheadWarning = action.app) }
            }

            AppsAction.OnDismissAheadWarning -> {
                _state.update { it.copy(appAheadWarning = null) }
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
                checkAllForUpdates(userInitiated = true)
            }

            AppsAction.OnRefresh -> {
                refresh()
            }

            AppsAction.OnLifecycleResume -> {
                onHostResumed()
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
                val sessionStatus =
                    runCatching { externalImportRepository.matchSession.value.status }.getOrNull()
                if (sessionStatus == ExternalMatchSessionStatus.WAITING_FOR_NETWORK) {
                    viewModelScope.launch(RequestResidencyElement(RequestResidency.BackgroundResident)) {
                        _state.update {
                            it.copy(
                                linkSearchLoading = true,
                                linkWaitingForNetwork = true,
                                linkSearchError = null,
                            )
                        }
                        try {
                            externalImportRepository.retryMatchSession()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logger.warn("Smart match retry failed for ${app.packageName}: ${e.message}")
                            val message = e.toLoadErrorMessage(Res.string.link_smart_search_failed)
                            _state.update {
                                it.copy(
                                    linkSearchLoading = false,
                                    linkWaitingForNetwork = false,
                                    linkSearchError = message,
                                )
                            }
                        }
                    }
                } else {
                    startSmartMatch(app)
                }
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
                        linkWaitingForNetwork = false,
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

            is AppsAction.OnToggleDetectRebuilds -> {
                toggleDetectRebuilds(action.packageName, action.enabled)
            }

            is AppsAction.OnToggleUpdateCheck -> {
                toggleUpdateCheck(action.packageName, action.enabled)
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
                variantPickerJob?.cancel()
                variantPickerJob = null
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
                    val _ = runCatching { tweaksRepository.setExternalImportBannerDismissedAtCount(current) }
                    _events.send(AppsEvent.NavigateToExternalImport)
                }
            }

            AppsAction.OnImportProposalDismiss -> {
                val current = _state.value.pendingExternalImportCount
                localBannerDismissedAtCount = maxOf(localBannerDismissedAtCount, current)
                _state.update { it.copy(showImportProposalBanner = false) }
                viewModelScope.launch {
                    val _ = runCatching { tweaksRepository.setExternalImportBannerDismissedAtCount(current) }
                }
            }

            AppsAction.OnRescanForGithubApps -> {
                localBannerDismissedAtCount = 0
                _state.update { it.copy(showImportProposalBanner = false) }
                viewModelScope.launch {
                    val _ = runCatching { tweaksRepository.setExternalImportBannerDismissedAtCount(0) }
                    _events.send(AppsEvent.NavigateToExternalImport)
                }
            }
        }
    }

    private fun togglePreReleases(
        packageName: String,
        enabled: Boolean,
    ) {
        viewModelScope.launch {
            val changedAt = Clock.System.now().toEpochMilliseconds()
            try {
                installedAppsRepository.setIncludePreReleases(packageName, enabled)
                installedAppsRepository.checkForUpdates(
                    packageName = packageName,
                    demand = TaskDemand.ForegroundNeeded,
                    userInitiated = true,
                )
                syncRecheckPendingFromLastResult(packageName, changedAt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                markRecheckPending(packageName)
                logger.error("Failed to toggle pre-releases for $packageName: ${e.message}")
            }
        }
    }

    private fun toggleDetectRebuilds(
        packageName: String,
        enabled: Boolean,
    ) {
        viewModelScope.launch {
            val changedAt = Clock.System.now().toEpochMilliseconds()
            try {
                installedAppsRepository.setDetectAssetRebuildsInRelease(packageName, enabled)
                syncRecheckPendingFromLastResult(packageName, changedAt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                markRecheckPending(packageName)
                logger.error("Failed to toggle rebuild detection for $packageName: ${e.message}")
            }
        }
    }

    private suspend fun syncRecheckPendingFromLastResult(
        packageName: String,
        changedAt: Long,
    ) {
        // Without an answer the check leaves the stored result alone, so it still belongs to the old setting.
        val app = installedAppsRepository.getAppByPackage(packageName)
        val isUnanswered = app != null && app.updateCheckEnabled && app.lastCheckedAt < changedAt
        val result =
            runCatching { installedAppsRepository.getUpdateCheckResult(packageName) }
                .getOrNull()
        when {
            isUnanswered -> markRecheckPending(packageName)
            result == null -> Unit
            result.availability is UpdateAvailability.Unknown -> markRecheckPending(packageName)
            else -> clearRecheckPending(packageName)
        }
    }

    // Any later check moves lastCheckedAt past this mark, no matter who started it.
    private fun markRecheckPending(packageName: String) {
        recheckPendingPackages.update { it + (packageName to Clock.System.now().toEpochMilliseconds()) }
    }

    private fun clearRecheckPending(packageName: String) {
        recheckPendingPackages.update { it - packageName }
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
                installedAppsRepository.checkForUpdates(
                    packageName = packageName,
                    demand = TaskDemand.ForegroundNeeded,
                    userInitiated = true,
                )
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
        variantPickerJob?.cancel()
        variantPickerJob =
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
            val changedAt = Clock.System.now().toEpochMilliseconds()
            try {
                installedAppsRepository.setPreferredVariant(
                    packageName = app.packageName,
                    variant = variant,
                )
                syncRecheckPendingFromLastResult(app.packageName, changedAt)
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
            val changedAt = Clock.System.now().toEpochMilliseconds()
            try {
                installedAppsRepository.setAssetFilter(
                    packageName = app.packageName,
                    regex = draftFilter.takeIf { it.isNotEmpty() },
                    fallbackToOlderReleases = draftFallback,
                )
                syncRecheckPendingFromLastResult(app.packageName, changedAt)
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

    private data class AppsFeedSnapshot(
        val apps: List<InstalledApp>,
        val sortRule: AppSortRule,
        val syncInFlight: Boolean,
        val pendingRechecks: Map<String, Long>,
    )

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
        val recheckPendingSince = recheckPendingPackages.value[packageName]
        if (recheckPendingSince != null && row.lastCheckedAt < recheckPendingSince) return null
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
                // Network, gateway-denial and rate-limit failures must surface as the real
                // failure instead of being flattened into a "no release" verdict.
                logger.error("Failed to resolve the tracked release for ${app.packageName}: ${e.message}")
                throw e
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

    @Suppress("LongMethod", "CyclomaticComplexMethod", "ThrowsCount", "TooGenericExceptionCaught")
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

                    val existingPath =
                        downloader.getDownloadedFilePath(
                            AssetFileName.scoped(app.repoOwner, app.repoName, latestAssetName),
                        )
                    if (existingPath != null) {
                        val file = File(existingPath)
                        try {
                            val apkInfo =
                                installer.getApkInfoExtractor().extractPackageInfo(existingPath)
                            val normalizedExisting =
                                apkInfo?.versionName?.removePrefix("v")?.removePrefix("V") ?: ""
                            val normalizedLatest =
                                latestVersion.removePrefix("v").removePrefix("V")
                            val gateBlocked =
                                ApkInstallGate.evaluate(
                                    expectedPackageName = app.packageName,
                                    existingTarget = app.toDomain(),
                                    apkInfo = apkInfo,
                                    allowDowngrade = false,
                                ) != ApkInstallDecision.Proceed
                            if (normalizedExisting != normalizedLatest || gateBlocked) {
                                val deleted = file.delete()
                                logger.debug(
                                    "Deleted mismatched existing file ($normalizedExisting != $normalizedLatest, " +
                                        "gateBlocked=$gateBlocked): $deleted",
                                )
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
                            enforceTargetPackage = true,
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
                                downloadOrchestrator.dismiss(app.packageName)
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
                                    UpdateState.Error(
                                        orchestratorResult.message ?: getString(Res.string.download_failed),
                                        orchestratorResult.reason,
                                    ),
                                )
                                return@launch
                            }
                        }

                    val filePath = downloaded.filePath
                    val apkInfo =
                        installer.getApkInfoExtractor().extractPackageInfo(filePath)

                    val currentApp = installedAppsRepository.getAppByPackage(app.packageName)
                    val parkedBeforeHandoff =
                        currentApp?.takeIf { it.isPendingInstall && it.pendingInstallFilePath == filePath }
                    val gateDecision =
                        ApkInstallGate.evaluate(
                            expectedPackageName = app.packageName,
                            existingTarget = currentApp ?: app.toDomain(),
                            apkInfo = apkInfo,
                            allowDowngrade = false,
                            allowSignerOverride = false,
                        )
                    if (gateDecision != ApkInstallDecision.Proceed) {
                        handleBlockedApkGate(
                            packageName = app.packageName,
                            filePath = filePath,
                            currentApp = currentApp,
                            parkedBeforeHandoff = parkedBeforeHandoff,
                            decision = gateDecision,
                        )
                        return@launch
                    }
                    val handoffStartedAt = Clock.System.now().toEpochMilliseconds()
                    if (currentApp != null) {
                        installedAppsRepository.updateApp(
                            currentApp.markDownloadedUpdate(
                                download = downloaded.download,
                                versionName = apkInfo?.versionName,
                                versionCode = apkInfo?.versionCode,
                                startedAt = handoffStartedAt,
                                filePath = filePath,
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
                            if (parkedBeforeHandoff != null) {
                                try {
                                    installedAppsRepository.updateApp(
                                        parkedBeforeHandoff.copy(pendingInstallStartedAt = null),
                                    )
                                } catch (revertEx: CancellationException) {
                                    throw revertEx
                                } catch (revertEx: Exception) {
                                    logger.error("Failed to revert handoff timestamp: ${revertEx.message}")
                                }
                                logger.error("Install failed for ${app.packageName}: ${e.message}")
                                downloadOrchestrator.reportInstallFailure(app.packageName, e.installFailureReason, e.message)
                                updateAppState(app.packageName, UpdateState.Error(e.toInstallErrorMessage()))
                                return@launch
                            }
                            installedAppsRepository.updatePendingStatus(app.packageName, false)
                            throw e
                        }

                    downloadOrchestrator.dismiss(app.packageName)
                    // A delegated install keeps its parked file: the card must offer Install until the
                    // system proves the new version landed, otherwise it silently reverts to Update.
                    if (installOutcome == InstallOutcome.COMPLETED) {
                        systemInstallSerializer.markCompleted(app.packageName)
                        try {
                            val needsSystemFallback =
                                apkInfo == null ||
                                    (apkInfo.versionCode <= 0L && currentApp?.pendingInstallVersionCode == null)
                            val sysInfo =
                                if (needsSystemFallback) {
                                    packageMonitor?.getInstalledPackageInfo(app.packageName)
                                } else {
                                    null
                                }
                            val settledCode =
                                apkInfo?.versionCode?.takeIf { it > 0L }
                                    ?: currentApp?.pendingInstallVersionCode?.takeIf { it > 0L }
                                    ?: sysInfo?.versionCode
                                    ?: app.installedVersionCode
                            val settledName =
                                apkInfo?.versionName?.takeIf { it.isNotBlank() }
                                    ?: sysInfo?.versionName?.takeIf { it.isNotBlank() }
                                    ?: downloaded.download.releaseTag
                            val settledAt = sysInfo?.lastUpdateTime ?: Clock.System.now().toEpochMilliseconds()
                            installedAppsRepository.settlePendingInstall(
                                packageName = app.packageName,
                                reached =
                                    PendingInstallResolution.Reached(
                                        resolvedTag = downloaded.download.releaseTag,
                                        versionName = settledName,
                                        versionCode = settledCode,
                                        installedAt = settledAt,
                                    ),
                                at = settledAt,
                            )
                            installedAppsRepository.discardParkedInstall(app.packageName, filePath)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (clearEx: Exception) {
                            logger.error("Failed to settle completed install: ${clearEx.message}")
                        }
                    }

                    updateAppState(app.packageName, UpdateState.Idle)

                    logger.debug("Launched installer for ${app.appName} $latestVersion, waiting for system confirmation")
                } catch (e: CancellationException) {
                    logger.debug("Update cancelled for ${app.packageName}")
                    updateAppState(app.packageName, UpdateState.Idle)
                    throw e
                } catch (_: RateLimitException) {
                    logger.debug("Rate limited during update for ${app.packageName}")
                    try {
                        // An older file that waited before this update keeps waiting.
                        if (!app.isPendingInstall) installedAppsRepository.updatePendingStatus(app.packageName, false)
                    } catch (clearEx: Exception) {
                        logger.error("Failed to clear pending status on rate limit: ${clearEx.message}")
                    }
                    updateAppState(app.packageName, UpdateState.Idle)
                    _events.send(
                        AppsEvent.ShowError(getString(Res.string.rate_limit_exceeded)),
                    )
                } catch (e: NoReleaseFoundException) {
                    reportMissingRelease(app, e)
                } catch (e: Exception) {
                    logger.error("Update failed for ${app.packageName}: ${e.message}")
                    try {
                        downloadOrchestrator.discard(app.packageName)
                    } catch (discardEx: CancellationException) {
                        throw discardEx
                    } catch (discardEx: Exception) {
                        logger.warn("Failed to discard orchestrator download on update error: ${discardEx.message}")
                    }
                    try {
                        if (!app.isPendingInstall) installedAppsRepository.updatePendingStatus(app.packageName, false)
                    } catch (clearEx: Exception) {
                        logger.error("Failed to clear pending status on error: ${clearEx.message}")
                    }
                    val message = e.toUpdateErrorMessage()
                    updateAppState(app.packageName, UpdateState.Error(message))
                    _events.send(AppsEvent.ShowError(getString(Res.string.failed_to_update, app.appName, message)))
                } finally {
                    activeUpdates.remove(app.packageName)
                    syncAppsWithOrchestratorSnapshot()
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
                            it.installedApp.hasActualUpdate &&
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
                                e.toLoadErrorMessage(Res.string.reviews_error_generic),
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
                // A failed row is not running any more, and its waiting file stays for the next try.
                if (appItem.updateState != UpdateState.Idle &&
                    appItem.updateState != UpdateState.Success &&
                    appItem.updateState !is UpdateState.Error
                ) {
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

    private suspend fun handleBlockedApkGate(
        packageName: String,
        filePath: String,
        currentApp: InstalledApp?,
        parkedBeforeHandoff: InstalledApp?,
        decision: ApkInstallDecision,
    ) {
        try {
            val file = File(filePath)
            if (file.exists()) file.delete()
        } catch (e: SecurityException) {
            logger.warn("Failed to delete blocked APK $filePath: ${e.message}")
        }
        downloadOrchestrator.dismiss(packageName)
        val clearedParked =
            parkedBeforeHandoff?.clearInstall()?.copy(
                pendingInstallFilePath = null,
                pendingInstallVersion = null,
                pendingInstallAssetName = null,
            )
        val baseRow = clearedParked ?: currentApp
        when (decision) {
            is ApkInstallDecision.PackageMismatch -> {
                if (clearedParked != null) {
                    installedAppsRepository.updateApp(clearedParked)
                }
                val message =
                    getString(
                        Res.string.update_package_mismatch,
                        decision.actualPackageName,
                        decision.expectedPackageName,
                    )
                logger.error(message)
                updateAppState(packageName, UpdateState.Error(message))
            }

            is ApkInstallDecision.SignerConflict -> {
                if (baseRow != null) {
                    installedAppsRepository.updateApp(baseRow.copy(advisory = UpdateAdvisory.SIGNER_CONFLICT))
                }
                updateAppState(packageName, UpdateState.Error(getString(Res.string.update_signing_key_mismatch)))
            }

            is ApkInstallDecision.VersionCodeDowngrade -> {
                if (baseRow != null) {
                    installedAppsRepository.updateApp(
                        baseRow.copy(
                            isUpdateAvailable = false,
                            advisory = UpdateAdvisory.DOWNGRADE_REQUIRED,
                        ),
                    )
                }
                val message = getString(Res.string.update_downgrade_blocked)
                updateAppState(packageName, UpdateState.Error(message))
                // The row's error goes away together with its update.
                _events.send(AppsEvent.ShowError(message))
            }

            ApkInstallDecision.Proceed -> {
                return
            }
        }
    }

    private fun updateAppState(
        packageName: String,
        state: UpdateState,
    ) {
        if (state !is UpdateState.Downloading) {
            progressDispatcher.submitTerminal(packageName, null)
        }
        _state.update { currentState ->
            currentState.copy(
                apps =
                    currentState.apps
                        .map { appItem ->
                            if (appItem.installedApp.packageName == packageName) {
                                appItem.copy(
                                    updateState = state,
                                    downloadProgress = null,
                                    error = if (state is UpdateState.Error) state.message else null,
                                    isBusy = computeIsBusy(appItem.installedApp.isPendingInstall, state),
                                )
                            } else {
                                appItem
                            }
                        }.toImmutableList(),
            )
        }
    }

    private fun updateAppProgress(
        packageName: String,
        progress: Int?,
    ) {
        if (progress == null) {
            progressDispatcher.submitTerminal(packageName, null)
        } else {
            progressDispatcher.submitProgress(packageName, progress)
        }
    }

    private fun observeOrchestratorDownloads() {
        viewModelScope.launch {
            downloadOrchestrator.downloads.collect { snapshot ->
                orchestratorSnapshot = snapshot
                try {
                    syncAppsWithOrchestratorSnapshot(snapshot, resolveDownloadFailedFallback())
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.warn("observeOrchestratorDownloads: mirroring failed: ${t.message}")
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun resolveDownloadFailedFallback(): String =
        try {
            getString(Res.string.download_failed)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            DEFAULT_DOWNLOAD_FAILED_MESSAGE
        }

    private fun syncAppsWithOrchestratorSnapshot(
        snapshot: Map<String, OrchestratedDownload> = orchestratorSnapshot,
        failedFallback: String = DEFAULT_DOWNLOAD_FAILED_MESSAGE,
    ) {
        val clearedProgress = mutableListOf<String>()
        val liveProgress = mutableListOf<Pair<String, Int?>>()
        var installedApps: List<InstalledAppUi> = emptyList()

        _state.update { current ->
            clearedProgress.clear()
            liveProgress.clear()
            installedApps = current.apps.map { it.installedApp }
            val knownPackages = installedApps.mapTo(mutableSetOf()) { it.packageName }
            val projected =
                current.apps
                    .map { item ->
                        val pkg = item.installedApp.packageName
                        projectAppItemWithProgress(
                            item,
                            snapshot[pkg],
                            activeUpdates[pkg]?.isActive == true,
                            failedFallback,
                            clearedProgress,
                            liveProgress,
                        )
                    }.toImmutableList()
            val appsChanged = projected.indices.any { idx -> projected[idx] !== current.apps[idx] }
            val transient = transientDownloads(snapshot, knownPackages, installedApps).toImmutableList()
            val hidden = hiddenRowPackages(snapshot, knownPackages).toImmutableSet()
            if (!appsChanged && current.inProgressDownloads == transient && current.hiddenRowPackages == hidden) {
                current
            } else {
                current.copy(
                    apps = if (appsChanged) projected else current.apps,
                    inProgressDownloads = transient,
                    hiddenRowPackages = hidden,
                )
            }
        }
        clearedProgress.forEach { progressDispatcher.submitTerminal(it, null) }
        liveProgress.forEach { (pkg, pct) -> updateAppProgress(pkg, pct) }
        settledCompletedAliasKeys(snapshot, installedApps).forEach(downloadOrchestrator::dismiss)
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
            val reason: InstallFailureReason? = null,
        ) : OrchestratorResult
    }

    private suspend fun Throwable.toUpdateErrorMessage(): String =
        if (this is InstallFailedException) toInstallErrorMessage() else toLoadErrorMessage(Res.string.error_unknown)

    private suspend fun Throwable.toInstallErrorMessage(): String = getString(installFailureReason.messageResource)

    private suspend fun OrchestratedDownload.explainFailure(): String? =
        failureCode.downloadFailureResource()?.let { getString(it) } ?: errorMessage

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
                OrchestratorResult.Failed(terminal.explainFailure(), terminal.installFailureReason)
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
        val job =
            viewModelScope.launch {
                try {
                    installParked(app)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.error("Failed to install pending app ${app.packageName}: ${t.message}")
                    updateAppState(app.packageName, UpdateState.Error(t.toInstallErrorMessage()))
                } finally {
                    activeUpdates.remove(app.packageName)
                    syncAppsWithOrchestratorSnapshot()
                }
            }
        activeUpdates[app.packageName] = job
    }

    private suspend fun installParked(app: InstalledAppUi) {
        updateAppState(app.packageName, UpdateState.Installing)
        val waiting = downloadOrchestrator.downloads.value[app.packageName]
        val filePath = waiting?.filePath ?: app.pendingInstallFilePath
        if (filePath != null) {
            val apkInfo = installer.getApkInfoExtractor().extractPackageInfo(filePath)
            if (blockIfMismatched(app, filePath, apkInfo)) return
            if (waiting?.allowDowngrade != true && blockIfOlder(app, apkInfo)) return
        }
        val outcome = downloadOrchestrator.installPending(app.packageName)
        updateAppState(
            app.packageName,
            if (outcome == null) UpdateState.Error(getString(Res.string.install_failed_unknown)) else UpdateState.Idle,
        )
    }

    // The waiting file stays: the app's page asks about the older version and can install it.
    private suspend fun blockIfOlder(
        app: InstalledAppUi,
        apkInfo: ApkPackageInfo?,
    ): Boolean {
        val tracked = installedAppsRepository.getAppByPackage(app.packageName) ?: app.toDomain()
        val decision = ApkInstallGate.evaluate(expectedPackageName = null, existingTarget = tracked, apkInfo = apkInfo)
        if (decision !is ApkInstallDecision.VersionCodeDowngrade) return false
        val message = getString(Res.string.update_downgrade_blocked)
        updateAppState(app.packageName, UpdateState.Error(message))
        // The entry of the waiting file resets the row to Idle right after this.
        _events.send(AppsEvent.ShowError(message))
        return true
    }

    private suspend fun blockIfMismatched(
        app: InstalledAppUi,
        filePath: String,
        apkInfo: ApkPackageInfo?,
    ): Boolean {
        val tracked = installedAppsRepository.getAppByPackage(app.packageName) ?: app.toDomain()
        val mismatch = apkInfo?.let { tracked.mismatchWith(it) } ?: return false
        val message =
            when (mismatch) {
                is UpdateMismatch.PackageName -> getString(Res.string.update_package_mismatch, mismatch.found, app.packageName)
                UpdateMismatch.SigningKey -> getString(Res.string.update_signing_key_mismatch)
            }
        logger.warn("Update blocked for ${app.packageName}: $mismatch")
        downloadOrchestrator.discard(app.packageName)
        installedAppsRepository.discardParkedInstall(app.packageName, filePath)
        installedAppsRepository.updatePendingStatus(app.packageName, false)
        // Last, because dropping the orchestrator entry resets the row to Idle.
        updateAppState(app.packageName, UpdateState.Error(message))
        _events.send(AppsEvent.ShowError(message))
        return true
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
                                UpdateState.Error(result.message ?: getString(Res.string.download_failed), result.reason),
                            )
                        }

                        is OrchestratorResult.AlreadyInstalled -> {
                            downloadOrchestrator.dismiss(app.packageName)
                            updateAppState(app.packageName, UpdateState.Idle)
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
                    updateAppState(app.packageName, UpdateState.Error(e.toUpdateErrorMessage()))
                } finally {
                    activeUpdates.remove(app.packageName)
                    syncAppsWithOrchestratorSnapshot()
                }
            }
        activeUpdates[app.packageName] = job
    }

    private fun removeFromLibrary(app: InstalledAppUi) {
        val packageName = app.packageName
        viewModelScope.launch {
            try {
                activeUpdates.remove(packageName)?.cancel()
                try {
                    downloadOrchestrator.discard(packageName)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.warn("removeFromLibrary: orchestrator discard failed for $packageName: ${t.message}")
                }
                val removed = installedAppsRepository.removeFromLibrary(packageName, externalImportRepository)
                _state.update { current ->
                    current.copy(
                        apps =
                            current.apps
                                .filterNot { it.installedApp.packageName == packageName }
                                .toImmutableList(),
                    )
                }
                val message = getString(Res.string.remove_from_library_done, app.appName)
                _events.send(
                    if (removed != null) {
                        AppsEvent.ShowRemovedFromLibrary(message, removed)
                    } else {
                        AppsEvent.ShowSuccess(message)
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("removeFromLibrary failed for $packageName: ${e.message}")
                _events.send(
                    AppsEvent.ShowError(
                        getString(AppsRes.string.apps_remove_from_library_failure, app.appName),
                    ),
                )
            }
        }
    }

    private fun undoRemoveFromLibrary(removed: RemovedLibraryApp) {
        viewModelScope.launch {
            try {
                installedAppsRepository.undoRemoveFromLibrary(removed, externalImportRepository)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Undo of the removal failed for ${removed.row.packageName}: ${e.message}")
                _events.send(AppsEvent.ShowError(getString(Res.string.external_import_undo_failed)))
            }
        }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "ThrowsCount")
    private fun discardPendingInstall(app: InstalledAppUi) {
        viewModelScope.launch {
            val row =
                try {
                    installedAppsRepository.getAppByPackage(app.packageName)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.warn("discardPendingInstall: row lookup failed for ${app.packageName}: ${t.message}")
                    null
                }
            val expectedPath = row?.pendingInstallFilePath ?: app.pendingInstallFilePath
            val reallyInstalled = row?.isReallyInstalled() ?: !app.isPendingInstall
            val systemInstalled =
                packageMonitor?.let { monitor ->
                    try {
                        monitor.isPackageInstalled(app.packageName)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        logger.warn(
                            "discardPendingInstall: package monitor failed for ${app.packageName}: ${t.message}",
                        )
                        true
                    }
                } ?: true

            if (expectedPath != null) {
                try {
                    installedAppsRepository.discardParkedInstall(app.packageName, expectedPath)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.warn(
                        "discardPendingInstall: parked install discard failed for ${app.packageName}: ${t.message}",
                    )
                }
            }
            try {
                downloadOrchestrator.discard(app.packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.warn("discardPendingInstall: orchestrator discard failed: ${t.message}")
            }
            updateAppState(app.packageName, UpdateState.Idle)

            // A row that was never installed is only a placeholder and can be removed. An
            // installed app keeps its installed_apps row even when its parked update is discarded.
            if (reallyInstalled || systemInstalled) return@launch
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

    private var smartMatchJob: Job? = null
    private var loadDeviceAppsJob: Job? = null
    private var validateRepoJob: Job? = null
    private var variantPickerJob: Job? = null

    @Suppress("LongMethod")
    private fun startSmartMatch(app: zed.rainxch.apps.presentation.model.DeviceAppUi) {
        smartMatchJob?.cancel()
        _state.update {
            it.copy(
                selectedDeviceApp = app,
                linkStep = LinkStep.SmartMatch,
                linkSearchLoading = true,
                linkWaitingForNetwork = false,
                linkSuggestions = persistentListOf(),
                linkSearchError = null,
                repoUrl = "",
                repoValidationError = null,
                fetchedRepoInfo = null,
            )
        }
        smartMatchJob =
            viewModelScope.launch(RequestResidencyElement(RequestResidency.BackgroundResident)) {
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
                    val results = externalImportRepository.startMatchSession(listOf(candidate))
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
                            linkWaitingForNetwork = false,
                            linkSuggestions = suggestions,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn("Smart match failed for ${app.packageName}: ${e.message}")
                    val message = e.toLoadErrorMessage(Res.string.link_smart_search_failed)
                    _state.update {
                        it.copy(
                            linkSearchLoading = false,
                            linkWaitingForNetwork = false,
                            linkSearchError = message,
                        )
                    }
                }
            }
    }

    private fun openLinkSheet() {
        loadDeviceAppsJob?.cancel()
        loadDeviceAppsJob =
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
                        linkSelectedAsset = null,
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
        loadDeviceAppsJob?.cancel()
        loadDeviceAppsJob = null
        validateRepoJob?.cancel()
        validateRepoJob = null
        val closeSession = _state.value.selectedDeviceApp != null
        if (closeSession) {
            viewModelScope.launch {
                try {
                    externalImportRepository.closeMatchSession()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn("Failed to close smart-match session: ${e.message}")
                }
            }
        }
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
                linkWaitingForNetwork = false,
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

        validateRepoJob?.cancel()
        validateRepoJob =
            viewModelScope.launch {
                val customHosts =
                    try {
                        tweaksRepository.getCustomForgeHosts().first()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        emptySet()
                    }
                val parsedRef =
                    zed.rainxch.core.domain.utils.RepositoryUrlParser
                        .parse(url, customHosts)
                if (parsedRef == null) {
                    _state.update { it.linkValidationFailed(getString(Res.string.invalid_github_url)) }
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
                        _state.update { it.linkValidationFailed(getString(Res.string.repo_not_found, owner, repo)) }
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
                            _state.update { it.linkValidationFailed(getString(Res.string.external_import_error_link_failed)) }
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
                    _state.update { it.linkValidationFailed(getString(Res.string.rate_limit_try_again)) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.error("Failed to link app", e)
                    _state.update { it.linkValidationFailed(getString(Res.string.external_import_error_link_failed)) }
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
                val message = e.toLoadErrorMessage(Res.string.external_import_error_link_failed)
                _state.update {
                    it.copy(
                        linkSelectedAsset = null,
                        linkDownloadProgress = null,
                        linkValidationStatus = null,
                        repoValidationError = message,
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
                val fileName = "komi-store-apps-${Clock.System.now().toEpochMilliseconds()}.json"
                shareManager.shareFile(fileName, json)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Export failed: ${e.message}")
                _events.send(
                    AppsEvent.ShowError(
                        getString(
                            Res.string.export_failed,
                            getString(Res.string.reviews_error_generic),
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
            val message = e.toLoadErrorMessage(Res.string.reviews_error_generic)
            _events.send(AppsEvent.ShowError(getString(Res.string.import_failed, message)))
        } finally {
            _state.update { it.copy(isImporting = false) }
        }
    }

    private fun exportObtainium() {
        viewModelScope.launch {
            _state.update { it.copy(isExporting = true) }
            try {
                val json = appsRepository.exportObtainium()
                val fileName = "komi-store-obtainium-${Clock.System.now().toEpochMilliseconds()}.json"
                shareManager.shareFile(fileName, json)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Obtainium export failed: ${e.message}")
                _events.send(
                    AppsEvent.ShowError(
                        getString(Res.string.export_failed, getString(Res.string.reviews_error_generic)),
                    ),
                )
            } finally {
                _state.update { it.copy(isExporting = false) }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()

        progressDispatcher.clear()
        updateAllJob?.cancel()
        smartMatchJob?.cancel()
        loadDeviceAppsJob?.cancel()
        validateRepoJob?.cancel()
        variantPickerJob?.cancel()
        val packageNames =
            (
                activeUpdates.keys +
                    downloadOrchestrator.downloads.value
                        .filterValues { entry ->
                            entry.stage.phase == DownloadStagePhase.Live ||
                                entry.stage.phase == DownloadStagePhase.Installing
                        }.keys
            ).toSet()
                .toList()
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
