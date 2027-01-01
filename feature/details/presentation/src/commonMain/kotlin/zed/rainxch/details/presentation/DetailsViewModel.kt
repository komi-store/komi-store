package zed.rainxch.details.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.format
import kotlinx.datetime.format.char
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.getString
import zed.rainxch.core.domain.helpers.BrowserHelper
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.isEffectivelyPreRelease
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RefreshError
import zed.rainxch.core.domain.model.error.RefreshException
import zed.rainxch.core.domain.model.installation.ApkInstallDecision
import zed.rainxch.core.domain.model.installation.ApkInstallGate
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.InstallerType
import zed.rainxch.core.domain.model.installation.PendingInstallResolution
import zed.rainxch.core.domain.model.installation.hasActualUpdate
import zed.rainxch.core.domain.model.installation.isParkedBuildRepublished
import zed.rainxch.core.domain.model.installation.isReallyInstalled
import zed.rainxch.core.domain.model.installation.isRecheckPending
import zed.rainxch.core.domain.model.installation.pendingInstallResolution
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.repository.FavoriteRepo
import zed.rainxch.core.domain.model.reviews.ReviewTarget
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.ReviewsRepository
import zed.rainxch.core.domain.repository.SeenReposRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.repository.settlePendingInstall
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.GatewayStatusObserver
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.UserRetry
import zed.rainxch.core.domain.scheduling.WriteOutcome
import zed.rainxch.core.domain.scheduling.WriteSubmissionRunner
import zed.rainxch.core.domain.scheduling.userRetryIf
import zed.rainxch.core.domain.system.ApkInspector
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.DownloadStagePhase
import zed.rainxch.core.domain.system.InstallFailureReason
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.installFailureReason
import zed.rainxch.core.domain.system.phase
import zed.rainxch.core.domain.use_cases.RemovedLibraryApp
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import zed.rainxch.core.domain.use_cases.removeFromLibrary
import zed.rainxch.core.domain.use_cases.undoRemoveFromLibrary
import zed.rainxch.core.domain.utils.AssetFilter
import zed.rainxch.core.domain.utils.AssetOwnership
import zed.rainxch.core.domain.utils.AssetVariant
import zed.rainxch.core.domain.utils.ReleaseLines
import zed.rainxch.core.domain.utils.VersionMath
import zed.rainxch.core.domain.utils.isArchiveAsset
import zed.rainxch.core.domain.utils.platforms
import zed.rainxch.core.domain.utils.toDiscoveryPlatform
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import zed.rainxch.core.presentation.utils.daysSinceIso
import zed.rainxch.core.presentation.utils.downloadFailureResource
import zed.rainxch.core.presentation.utils.messageResource
import zed.rainxch.core.presentation.utils.toLoadErrorMessage
import zed.rainxch.details.domain.model.ApkValidationResult
import zed.rainxch.details.domain.model.CachedReleases
import zed.rainxch.details.domain.model.FingerprintCheckResult
import zed.rainxch.details.domain.model.ReleaseCategory
import zed.rainxch.details.domain.model.SaveInstalledAppParams
import zed.rainxch.details.domain.model.UpdateInstalledAppParams
import zed.rainxch.details.domain.model.WindowsZip
import zed.rainxch.details.domain.repository.DetailsRepository
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.domain.system.AttestationVerifier
import zed.rainxch.details.domain.system.InstallationManager
import zed.rainxch.details.domain.system.VerificationResult
import zed.rainxch.details.domain.util.VersionHelper
import zed.rainxch.details.presentation.components.resolveSmartInstallCtaState
import zed.rainxch.details.presentation.components.states.ErrorKind
import zed.rainxch.details.presentation.components.states.toErrorKind
import zed.rainxch.details.presentation.model.AttestationStatus
import zed.rainxch.details.presentation.model.DowngradeWarning
import zed.rainxch.details.presentation.model.DownloadStage
import zed.rainxch.details.presentation.model.InstallLogItem
import zed.rainxch.details.presentation.model.LogResult
import zed.rainxch.details.presentation.model.LogResult.Error
import zed.rainxch.details.presentation.model.SigningKeyWarning
import zed.rainxch.details.presentation.model.SupportedLanguages
import zed.rainxch.details.presentation.model.TranslationState
import zed.rainxch.details.presentation.res.details_remove_from_library_failure
import zed.rainxch.details.presentation.utils.autoTranslateTargetLanguage
import zed.rainxch.details.presentation.utils.deviceTranslationTarget
import zed.rainxch.details.presentation.utils.hasCurrentInstaller
import zed.rainxch.details.presentation.utils.likelyWindowsZips
import zed.rainxch.details.presentation.utils.shouldAutoTranslate
import zed.rainxch.details.presentation.utils.starErrorResource
import zed.rainxch.details.presentation.utils.windowsZipsIn
import zed.rainxch.details.presentation.utils.withoutRefusedMsix
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.added_to_favourites
import zed.rainxch.githubstore.core.presentation.res.apps_recheck_pending
import zed.rainxch.githubstore.core.presentation.res.archive_save_failed
import zed.rainxch.githubstore.core.presentation.res.archive_saved
import zed.rainxch.githubstore.core.presentation.res.download_file_replaced
import zed.rainxch.githubstore.core.presentation.res.external_import_undo_failed
import zed.rainxch.githubstore.core.presentation.res.failed_to_load_details
import zed.rainxch.githubstore.core.presentation.res.failed_to_open_app
import zed.rainxch.githubstore.core.presentation.res.failed_to_share_link
import zed.rainxch.githubstore.core.presentation.res.failed_to_uninstall
import zed.rainxch.githubstore.core.presentation.res.installer_saved_downloads
import zed.rainxch.githubstore.core.presentation.res.link_copied_to_clipboard
import zed.rainxch.githubstore.core.presentation.res.rate_limit_exceeded
import zed.rainxch.githubstore.core.presentation.res.rate_limit_exceeded_retry_in
import zed.rainxch.githubstore.core.presentation.res.rate_limit_exceeded_signin_hint
import zed.rainxch.githubstore.core.presentation.res.releases_unavailable_temporarily
import zed.rainxch.githubstore.core.presentation.res.remove_from_library_done
import zed.rainxch.githubstore.core.presentation.res.removed_from_favourites
import zed.rainxch.githubstore.core.presentation.res.star_added
import zed.rainxch.githubstore.core.presentation.res.star_removed
import zed.rainxch.githubstore.core.presentation.res.star_sign_in_required
import zed.rainxch.githubstore.core.presentation.res.star_update_failed
import zed.rainxch.githubstore.core.presentation.res.translation_failed
import zed.rainxch.githubstore.core.presentation.res.update_package_mismatch
import zed.rainxch.githubstore.core.presentation.res.variant_first_pin_toast
import zed.rainxch.githubstore.core.presentation.res.variant_first_pin_toast_generic
import zed.rainxch.githubstore.core.presentation.res.variant_unpinned_toast
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock.System
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import zed.rainxch.core.domain.system.DownloadStage as OrchestratorStage
import zed.rainxch.details.presentation.res.Res as DetailsRes

// The backend serves a copy up to an hour old, so re-reading a younger list can't return anything newer.
private const val RELEASES_REVALIDATE_MIN_AGE_MS = 60L * 60L * 1000L
private const val WINDOWS_ZIP_RETRIES = 2
private val WINDOWS_ZIP_WAIT = 1500.milliseconds
private val WINDOWS_ZIP_RETRY_DELAY = 4.seconds

@Suppress("LongParameterList")
class DetailsViewModel(
    args: GithubStoreGraph.DetailsScreen,
    private val detailsRepository: DetailsRepository,
    private val installer: Installer,
    private val platform: Platform,
    private val helper: BrowserHelper,
    private val shareManager: ShareManager,
    private val installedAppsRepository: InstalledAppsRepository,
    private val favouritesRepository: FavouritesRepository,
    private val starredRepository: StarredRepository,
    private val packageMonitor: PackageMonitor,
    private val syncInstalledAppsUseCase: SyncInstalledAppsUseCase,
    private val translationRepository: TranslationRepository,
    private val logger: KomiStoreLogger,
    private val tweaksRepository: TweaksRepository,
    private val seenReposRepository: SeenReposRepository,
    private val installationManager: InstallationManager,
    private val attestationVerifier: AttestationVerifier,
    private val downloadOrchestrator: DownloadOrchestrator,
    private val externalImportRepository: ExternalImportRepository,
    private val apkInspector: ApkInspector,
    private val systemInstallSerializer: zed.rainxch.core.domain.system.SystemInstallSerializer,
    private val userSessionRepository: UserSessionRepository,
    private val reviewsRepository: ReviewsRepository,
    private val appScope: CoroutineScope,
    private val gatewayStatusObserver: GatewayStatusObserver? = null,
    private val writeSubmissionRunner: WriteSubmissionRunner? = null,
) : ViewModel() {
    private val repositoryId: Long = args.repositoryId
    private val ownerParam: String = args.owner
    private val repoParam: String = args.repo
    private val sourceHostParam: String? = args.sourceHost
    private val isComingFromUpdate: Boolean = args.isComingFromUpdate
    private val packageNameParam: String? = args.packageName

    internal constructor(
        repositoryId: Long,
        ownerParam: String,
        repoParam: String,
        sourceHostParam: String?,
        detailsRepository: DetailsRepository,
        installer: Installer,
        platform: Platform,
        helper: BrowserHelper,
        shareManager: ShareManager,
        installedAppsRepository: InstalledAppsRepository,
        favouritesRepository: FavouritesRepository,
        starredRepository: StarredRepository,
        packageMonitor: PackageMonitor,
        syncInstalledAppsUseCase: SyncInstalledAppsUseCase,
        translationRepository: TranslationRepository,
        logger: KomiStoreLogger,
        isComingFromUpdate: Boolean,
        tweaksRepository: TweaksRepository,
        seenReposRepository: SeenReposRepository,
        installationManager: InstallationManager,
        attestationVerifier: AttestationVerifier,
        downloadOrchestrator: DownloadOrchestrator,
        externalImportRepository: ExternalImportRepository,
        apkInspector: ApkInspector,
        systemInstallSerializer: zed.rainxch.core.domain.system.SystemInstallSerializer,
        userSessionRepository: UserSessionRepository,
        reviewsRepository: ReviewsRepository,
        appScope: CoroutineScope,
        packageNameParam: String? = null,
        gatewayStatusObserver: GatewayStatusObserver? = null,
        writeSubmissionRunner: WriteSubmissionRunner? = null,
    ) : this(
        args =
            GithubStoreGraph.DetailsScreen(
                repositoryId = repositoryId,
                owner = ownerParam,
                repo = repoParam,
                isComingFromUpdate = isComingFromUpdate,
                sourceHost = sourceHostParam,
                packageName = packageNameParam,
            ),
        detailsRepository = detailsRepository,
        installer = installer,
        platform = platform,
        helper = helper,
        shareManager = shareManager,
        installedAppsRepository = installedAppsRepository,
        favouritesRepository = favouritesRepository,
        starredRepository = starredRepository,
        packageMonitor = packageMonitor,
        syncInstalledAppsUseCase = syncInstalledAppsUseCase,
        translationRepository = translationRepository,
        logger = logger,
        tweaksRepository = tweaksRepository,
        seenReposRepository = seenReposRepository,
        installationManager = installationManager,
        attestationVerifier = attestationVerifier,
        downloadOrchestrator = downloadOrchestrator,
        externalImportRepository = externalImportRepository,
        apkInspector = apkInspector,
        systemInstallSerializer = systemInstallSerializer,
        userSessionRepository = userSessionRepository,
        reviewsRepository = reviewsRepository,
        appScope = appScope,
        gatewayStatusObserver = gatewayStatusObserver,
        writeSubmissionRunner = writeSubmissionRunner,
    )

    val sceneTicket: SceneTicket =
        SceneTicket(
            slot = SceneSlot.DetailPane,
            contentKey =
                "main:$repositoryId|$ownerParam|$repoParam|${sourceHostParam.orEmpty()}|${packageNameParam.orEmpty()}",
        )
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private val writeRunner: WriteSubmissionRunner =
        writeSubmissionRunner ?: WriteSubmissionRunner(scope = appScope)
    private var hasLoadedInitialData = false

    private val localDownloadJob = MutableStateFlow<Job?>(null)

    // The page's own key changes once the installed app is known; a running download keeps the key it started with.
    private val startedDownloadKey = MutableStateFlow<String?>(null)

    private var starCheckJob: Job? = null

    private var currentDownloadJob: Job?
        get() = localDownloadJob.value
        set(value) {
            localDownloadJob.value = value
            value?.invokeOnCompletion { localDownloadJob.compareAndSet(value, null) }
        }

    private var currentAssetName: String? = null

    // The app whose install this page handed to the system; its result arrives later.
    private var handedOffPackage: String? = null
    private val releaseWindowGate = ReleaseWindowGate()
    private var initialLoadJob: Job? = null

    @Volatile
    private var initialLoadCompleted = false
    private var installedAppSyncJob: Job? = null
    private var observeInstalledAppJob: Job? = null
    private var latestPreviewJob: Job? = null
    private var deferredSectionsJob: Job? = null
    private var secondaryFieldsJob: Job? = null

    // Reads that leaving the page cut off or that came up while it was hidden. They start again on return.
    @Volatile
    private var unfinishedReads = emptySet<UnfinishedRead>()

    // A page that was left has no network until it is entered again.
    @Volatile
    private var isSceneLeft = false

    // Set by a sign-in that answers the notice on the page, until what failed before it has been read again.
    @Volatile
    private var retryAfterSignIn = false
    private var refreshJob: Job? = null
    private var retryReleasesJob: Job? = null
    private var revalidateReleasesJob: Job? = null
    private var autoTranslateJob: Job? = null
    private val starTogglePending = AtomicBoolean(false)

    @Volatile
    private var favouriteTouched = false

    @Volatile
    private var starredTouched = false
    private var aboutTranslationJob: Job? = null
    private var whatsNewTranslationJob: Job? = null
    private var reviewsJob: Job? = null
    private var apkInspectJob: Job? = null
    private var toggleIncludeBetasJob: Job? = null

    // Fixed on the first load so the page cannot start fetching after a later setting change.
    @Volatile
    private var autoLoadSections: Boolean? = null

    // Set once the user picks a release, asset, channel or installed app; an update check then
    // leaves the selection where they put it.
    @Volatile
    private var hasUserPickedRelease = false

    // The file the user picked in the selected release.
    private var pickedAssetName: String? = null

    // Set on Windows only, for a repo without a current installer.
    private var windowsZip: WindowsZip? = null
    private var windowsZipRetryJob: Job? = null

    private val _state = MutableStateFlow(RawDetailsState(devicePlatform = platform.toDiscoveryPlatform()))
    val state: StateFlow<DetailsState> =
        _state
            .onStart {
                if (!hasLoadedInitialData) {
                    loadInitial()
                    observeApkInspectCoachmark()
                    observeChannelChipCoachmark()
                    observeCurrentUserForBadge()
                    observeShowAllPlatforms()
                    observeGatewayStatus()
                    observeSeedColors()

                    hasLoadedInitialData = true
                }
            }.map { it.toView() }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5000),
                DetailsState(),
            )

    private val _events = Channel<DetailsEvent>(capacity = Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private val rateLimited = AtomicBoolean(false)

    init {
        observeOrchestratorForDisplay()
        observeHandedOffInstall()
        observeAutoTranslateSetting()
        observeReviewChanges()
    }

    private fun observeReviewChanges() {
        sceneScope.launch {
            reviewsRepository.changes.collect { target ->
                val repo = _state.value.repository ?: return@collect
                if (target != repo.reviewTarget()) return@collect
                if (isSceneLeft) {
                    unfinishedReads += UnfinishedRead.Reviews
                } else {
                    loadReviewsPreview(repo)
                }
            }
        }
    }

    // The section stays hidden while the backend has reviews switched off or can't be reached.
    private fun loadReviewsPreview(repo: GithubRepoSummary) {
        reviewsJob?.cancel()
        reviewsJob =
            sceneScope.launch {
                reviewsRepository.getReviews(repo.reviewTarget()).onSuccess { page ->
                    _state.update {
                        it.copy(reviewSummary = page.summary, topReviews = page.reviews.take(PREVIEW_REVIEW_COUNT))
                    }
                }
            }
    }

    private fun GithubRepoSummary.reviewTarget() = ReviewTarget(owner = owner.login, name = name, host = sourceHost)

    private fun observeAutoTranslateSetting() {
        sceneScope.launch {
            tweaksRepository
                .getAutoTranslateEnabled()
                .distinctUntilChanged()
                .drop(1)
                .collect { enabled ->
                    aboutTranslationJob?.cancel()
                    whatsNewTranslationJob?.cancel()
                    if (enabled) {
                        maybeAutoTranslate(
                            readmeBody = _state.value.readmeMarkdown,
                            releaseDescription = _state.value.selectedRelease?.description,
                        )
                    } else {
                        _state.update {
                            it.copy(
                                aboutTranslation = TranslationState(),
                                whatsNewTranslation = TranslationState(),
                            )
                        }
                    }
                }
        }
    }

    fun confirmUninstall() {
        _state.update { it.copy(showUninstallConfirmation = false) }
        val installedApp = _state.value.installedApp ?: return
        logger.debug("Uninstalling app (confirmed): ${installedApp.packageName}")
        sceneScope.launch {
            try {
                installer.uninstall(installedApp.packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to request uninstall for ${installedApp.packageName}: ${e.message}")
                _events.send(
                    DetailsEvent.OnMessage(
                        getString(Res.string.failed_to_uninstall, installedApp.packageName),
                    ),
                )
            }
        }
    }

    private fun confirmUnlinkExternalApp() {
        _state.update { it.copy(showUnlinkConfirmation = false) }
        val installedApp = _state.value.installedApp ?: return
        val packageName = installedApp.packageName
        logger.debug("Removing app from library (stop tracking): $packageName")
        sceneScope.launch {
            try {
                currentDownloadJob?.cancel()
                try {
                    downloadOrchestrator.discard(packageName)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn("Failed to discard in-flight download for $packageName: ${e.message}")
                }
                val removed = installedAppsRepository.removeFromLibrary(packageName, externalImportRepository)
                val message = getString(Res.string.remove_from_library_done, installedApp.appName)
                _events.send(
                    if (removed != null) {
                        DetailsEvent.OnRemovedFromLibrary(message, removed)
                    } else {
                        DetailsEvent.OnMessage(message)
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to unlink $packageName: ${e.message}")
                _events.send(
                    DetailsEvent.OnMessage(
                        getString(DetailsRes.string.details_remove_from_library_failure),
                    ),
                )
            }
        }
    }

    private fun undoRemoveFromLibrary(removed: RemovedLibraryApp) {
        sceneScope.launch {
            try {
                installedAppsRepository.undoRemoveFromLibrary(removed, externalImportRepository)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Undo of the removal failed for ${removed.row.packageName}: ${e.message}")
                _events.send(DetailsEvent.OnMessage(getString(Res.string.external_import_undo_failed)))
            }
        }
    }

    fun onAction(action: DetailsAction) {
        when (action) {
            DetailsAction.Retry -> {
                loadInitial(isRetry = true)
            }

            DetailsAction.RetryReleases -> {
                retryReleases()
            }

            DetailsAction.LoadDeferredSections -> {
                loadDeferredSections()
            }

            DetailsAction.Refresh -> {
                val sections = _state.value.sectionsLoad
                when {
                    sections.phase == SectionsLoadPhase.Deferred ||
                        sections.phase == SectionsLoadPhase.Failed -> loadDeferredSections(isRetry = true)

                    else -> refresh()
                }
            }

            DetailsAction.OnDismissDowngradeWarning -> {
                dismissDowngradeWarning()
                dropDeclinedDownload()
            }

            DetailsAction.OnConfirmDowngradeInstall -> {
                val warning = _state.value.downgradeWarning ?: return
                dismissDowngradeWarning()
                val installedApp = _state.value.installedApp
                sceneScope.launch {
                    val consentStillApplies =
                        _state.value.selectedRelease?.tagName == warning.targetVersion
                    if (consentStillApplies &&
                        installedApp != null &&
                        VersionMath.isExactSameVersion(
                            installedApp.latestVersion,
                            warning.currentVersion,
                        )
                    ) {
                        installedAppsRepository.setSkippedReleaseTag(
                            installedApp.packageName,
                            installedApp.latestVersion,
                        )
                    }
                    if (_state.value.selectedRelease?.tagName == warning.targetVersion) {
                        install(ignoreDowngrade = true)
                    } else {
                        install()
                    }
                }
            }

            DetailsAction.OnConfirmDowngradeUninstall -> {
                val warning = _state.value.downgradeWarning ?: return
                dismissDowngradeWarning()
                dropDeclinedDownload()
                uninstallPackage(warning.packageName)
            }

            DetailsAction.OnDismissSigningKeyWarning -> {
                val warning = _state.value.signingKeyWarning
                _state.update {
                    it.copy(
                        signingKeyWarning = null,
                        downloadStage = DownloadStage.IDLE,
                    )
                }
                currentAssetName = null
                downloadOrchestrator.dismiss(currentDownloadKey())
                if (warning != null) {
                    downloadOrchestrator.dismiss(warning.pendingApkInfo.packageName)
                }
            }

            DetailsAction.OnOverrideSigningKeyWarning -> {
                overrideSigningKeyWarning()
            }

            DetailsAction.InstallPrimary -> {
                install()
            }

            DetailsAction.OnRequestUninstall -> {
                _state.update { it.copy(showUninstallConfirmation = true) }
            }

            DetailsAction.OnDismissUninstallConfirmation -> {
                _state.update { it.copy(showUninstallConfirmation = false) }
            }

            DetailsAction.OnConfirmUninstall -> {
                confirmUninstall()
            }

            DetailsAction.UninstallApp -> {
                uninstallApp()
            }

            DetailsAction.OnUnlinkExternalApp -> {
                _state.update { it.copy(showUnlinkConfirmation = true) }
            }

            DetailsAction.OnDismissUnlinkConfirmation -> {
                _state.update { it.copy(showUnlinkConfirmation = false) }
            }

            DetailsAction.OnConfirmUnlinkExternalApp -> {
                confirmUnlinkExternalApp()
            }

            is DetailsAction.OnUndoRemoveFromLibrary -> {
                undoRemoveFromLibrary(action.removed)
            }

            is DetailsAction.DownloadAsset -> {
                val release = _state.value.selectedRelease
                downloadAsset(
                    downloadUrl = action.downloadUrl,
                    assetName = action.assetName,
                    sizeBytes = action.sizeBytes,
                    releaseTag = release?.tagName ?: "",
                )
            }

            DetailsAction.PauseDownload -> {
                pauseCurrentDownload()
            }

            DetailsAction.ResumeDownload -> {
                resumeCurrentDownload()
            }

            DetailsAction.DiscardDownload -> {
                discardCurrentDownload()
            }

            DetailsAction.OnToggleFavorite -> {
                toggleFavourite()
            }

            DetailsAction.OnToggleStar -> {
                toggleStar()
            }

            DetailsAction.OnShareClick -> {
                share()
            }

            DetailsAction.UpdateApp -> {
                update()
            }

            DetailsAction.OpenApp -> {
                openApp()
            }

            DetailsAction.OpenRepoInBrowser -> {
                _state.value.repository?.htmlUrl?.let {
                    helper.openUrl(url = it)
                }
            }

            DetailsAction.OpenAuthorInBrowser -> {
                _state.value.userProfile?.htmlUrl?.let {
                    helper.openUrl(url = it)
                }
            }

            DetailsAction.OpenInObtainium -> {
                openObtainium()
            }

            DetailsAction.OpenInAppManager -> {
                openAppManager()
            }

            is DetailsAction.SelectReleaseCategory -> {
                hasUserPickedRelease = true
                pickedAssetName = null
                selectReleaseCategory(action)
            }

            is DetailsAction.SelectRelease -> {
                hasUserPickedRelease = true
                pickedAssetName = null
                val release = action.release
                val (installable, primary) = recomputeAssetsForRelease(release)
                val newInstalledApp =
                    pickPrimaryInstalledApp(
                        _state.value.installedApps,
                        primary?.name,
                        installable,
                        releaseTag = release.tagName,
                    )
                whatsNewTranslationJob?.cancel()

                _state.update {
                    it.copy(
                        installedApp = newInstalledApp,
                        selectedRelease = release,
                        installableAssets = installable,
                        primaryAsset = primary,
                        isVersionPickerVisible = false,
                        whatsNewTranslation = TranslationState(),
                        whatsNewMeasuredHeightPx = null,
                    )
                }

                maybeAutoTranslate(readmeBody = null, releaseDescription = release.description)
            }

            DetailsAction.ToggleVersionPicker -> {
                _state.update {
                    it.copy(isVersionPickerVisible = !it.isVersionPickerVisible)
                }
            }

            DetailsAction.ToggleAboutExpanded -> {
                _state.update {
                    it.copy(isAboutExpanded = !it.isAboutExpanded)
                }
            }

            DetailsAction.ToggleWhatsNewExpanded -> {
                _state.update {
                    it.copy(isWhatsNewExpanded = !it.isWhatsNewExpanded)
                }
            }

            is DetailsAction.OnAboutMeasured -> {
                val current = _state.value.aboutMeasuredHeightPx
                if (current == null || action.heightPx > current) {
                    _state.update { it.copy(aboutMeasuredHeightPx = action.heightPx) }
                }
            }

            is DetailsAction.OnWhatsNewMeasured -> {
                val current = _state.value.whatsNewMeasuredHeightPx
                if (current == null || action.heightPx > current) {
                    _state.update { it.copy(whatsNewMeasuredHeightPx = action.heightPx) }
                }
            }

            is DetailsAction.TranslateAbout -> {
                translateAbout(action.targetLanguageCode)
            }

            is DetailsAction.TranslateWhatsNew -> {
                translateWhatsNew(action.targetLanguageCode)
            }

            DetailsAction.ToggleAboutTranslation -> {
                _state.update {
                    val current = it.aboutTranslation
                    it.copy(aboutTranslation = current.copy(isShowingTranslation = !current.isShowingTranslation))
                }
            }

            DetailsAction.ToggleWhatsNewTranslation -> {
                _state.update {
                    val current = it.whatsNewTranslation
                    it.copy(whatsNewTranslation = current.copy(isShowingTranslation = !current.isShowingTranslation))
                }
            }

            is DetailsAction.ShowLanguagePicker -> {
                _state.update {
                    it.copy(
                        isLanguagePickerVisible = true,
                        languagePickerTarget = action.target,
                    )
                }
            }

            DetailsAction.DismissLanguagePicker -> {
                _state.update {
                    it.copy(isLanguagePickerVisible = false, languagePickerTarget = null)
                }
            }

            DetailsAction.OpenWithExternalInstaller -> {
                openExternalInstaller()
            }

            DetailsAction.DismissExternalInstallerPrompt -> {
                _state.value =
                    _state.value.copy(
                        showExternalInstallerPrompt = false,
                        pendingInstallFilePath = null,
                    )
            }

            DetailsAction.InstallWithExternalApp -> {
                installViaExternalApp()
            }

            DetailsAction.OnNavigateBackClick -> {
                // Handled in composable
            }

            is DetailsAction.OpenDeveloperProfile -> {
                // Handled in composable
            }

            is DetailsAction.OnPlatformChipClick -> {
                if (action.platform == _state.value.devicePlatform) {
                    jumpToDeviceBuild()
                } else {
                    _state.update { it.copy(handoffPlatform = action.platform) }
                }
            }

            DetailsAction.OnJumpToDeviceBuild -> {
                jumpToDeviceBuild()
            }

            DetailsAction.OnDismissPlatformHandoff -> {
                _state.update { it.copy(handoffPlatform = null) }
            }

            is DetailsAction.OnShareAssetLink -> {
                runCatching { shareManager.shareText(action.assetUrl) }
                    .onFailure { logger.warn("Share asset link failed: ${it.message}") }
            }

            is DetailsAction.OnMessage -> {
                // Handled in composable
            }

            is DetailsAction.SelectDownloadAsset -> {
                hasUserPickedRelease = true
                pickedAssetName = action.release.name
                val newPrimary =
                    pickPrimaryInstalledApp(
                        apps = _state.value.installedApps,
                        primaryAssetName = action.release.name,
                        releaseAssets = _state.value.installableAssets,
                        releaseTag = _state.value.selectedRelease?.tagName,
                    )
                _state.update { state ->
                    state.copy(
                        primaryAsset = action.release,
                        installedApp = newPrimary,
                    )
                }
                if (newPrimary != null) {
                    persistPreferredVariantOnPick(action.release)
                }
            }

            is DetailsAction.OnSelectInstalledApp -> {
                hasUserPickedRelease = true
                pickedAssetName = null
                switchToInstalledApp(action.packageName)
            }

            DetailsAction.ToggleReleaseAssetsPicker -> {
                _state.update { state -> state.copy(isReleaseSelectorVisible = !state.isReleaseSelectorVisible) }
            }

            DetailsAction.UnpinPreferredVariant -> {
                unpinPreferredVariant()
            }

            DetailsAction.ToggleIncludeBetas -> {
                acknowledgeChannelChipCoachmark()
                toggleIncludeBetas()
            }

            DetailsAction.ToggleDetectAssetRebuilds -> {
                toggleDetectAssetRebuilds()
            }

            DetailsAction.SwitchToStable -> {
                switchToStable()
            }

            DetailsAction.OnInspectApk -> {
                openApkInspectSheet()
            }

            DetailsAction.OnDismissApkInspect -> {
                apkInspectJob?.cancel()
                apkInspectJob = null
                _state.update {
                    it.copy(
                        isApkInspectSheetVisible = false,
                        isApkInspectLoading = false,
                    )
                }
            }

            DetailsAction.OnAcknowledgeApkInspectCoachmark -> {
                acknowledgeApkInspectCoachmark()
            }

            DetailsAction.OnAcknowledgeChannelChipCoachmark -> {
                acknowledgeChannelChipCoachmark()
            }

            is DetailsAction.OnToggleShowAllPlatforms -> {
                sceneScope.launch {
                    try {
                        tweaksRepository.setShowAllPlatforms(action.enabled)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        logger.warn("Toggle show-all-platforms failed: ${e.message}")
                    }
                }
            }

            is DetailsAction.OnDownloadForTransfer -> {
                helper.openUrl(action.assetUrl) { err ->
                    logger.warn("Open transfer download failed: $err")
                }
            }
        }
    }

    private fun openApkInspectSheet() {
        val installed = _state.value.installedApp
        val parkedPath = installed?.pendingInstallFilePath
        val packageName = installed?.packageName
        val isPending = installed?.isPendingInstall == true
        if (installed == null && parkedPath == null) {
            logger.warn("openApkInspectSheet: nothing inspectable in current state")
            return
        }
        _state.update {
            it.copy(
                isApkInspectSheetVisible = true,
                isApkInspectLoading = true,
                apkInspection = null,
            )
        }
        apkInspectJob?.cancel()
        apkInspectJob =
            sceneScope.launch {
                val inspection =
                    if (packageName != null && !isPending) {
                        apkInspector.inspectInstalled(packageName)
                            ?: parkedPath?.let { apkInspector.inspectFile(it) }
                    } else if (parkedPath != null) {
                        apkInspector.inspectFile(parkedPath)
                            ?: packageName?.let { apkInspector.inspectInstalled(it) }
                    } else if (packageName != null) {
                        apkInspector.inspectInstalled(packageName)
                    } else {
                        null
                    }
                _state.update {
                    it.copy(
                        isApkInspectLoading = false,
                        apkInspection = inspection,
                    )
                }

                acknowledgeApkInspectCoachmark()
            }
    }

    private fun acknowledgeApkInspectCoachmark() {
        if (!_state.value.isApkInspectCoachmarkPending) return
        _state.update { it.copy(isApkInspectCoachmarkPending = false) }
        sceneScope.launch {
            runCatching { tweaksRepository.setApkInspectCoachmarkShown(true) }
                .onFailure { t ->
                    logger.warn("Failed to persist APK inspect coachmark flag: ${t.message}")
                }
        }
    }

    private fun acknowledgeChannelChipCoachmark() {
        _state.update { it.copy(isChannelChipCoachmarkPending = false) }
        sceneScope.launch {
            runCatching { tweaksRepository.setChannelChipCoachmarkShown(true) }
                .onFailure { t ->
                    logger.warn("Failed to persist channel chip coachmark flag: ${t.message}")
                }
        }
    }

    private data class ReleaseInsights(
        val stalledStableSinceDays: Int?,
        val mergedChangelog: String?,
        val mergedChangelogBaseTag: String?,
        val latestStableHasInstallableAsset: Boolean,
    )

    private fun computeReleaseInsights(
        allReleases: List<GithubRelease>,
        installedApp: InstalledApp?,
    ): ReleaseInsights {
        val (merged, mergedBase) =
            if (installedApp != null && allReleases.size > 1) {
                val installedTag = installedApp.installedVersion
                val newer =
                    allReleases.filter { release ->
                        VersionMath.isVersionNewer(release.tagName, installedTag)
                    }
                if (newer.size >= 2) {
                    val body =
                        newer.joinToString(separator = "\n\n") { release ->
                            val heading = "— ${release.tagName} —"
                            val notes = release.description?.trim().orEmpty()
                            if (notes.isEmpty()) heading else "$heading\n$notes"
                        }
                    body to installedTag
                } else {
                    null to null
                }
            } else {
                null to null
            }

        val latestStable =
            allReleases
                .filter { !it.isEffectivelyPreRelease() }
                .maxByOrNull { it.publishedAt }

        val stalledDays: Int? =
            run {
                val stable = latestStable ?: return@run null
                val preReleasesAfter =
                    allReleases.any { release ->
                        release.isEffectivelyPreRelease() &&
                            VersionMath.isVersionNewer(release.tagName, stable.tagName)
                    }
                if (!preReleasesAfter) return@run null
                val days = daysSinceIso(stable.publishedAt) ?: return@run null
                if (days >= STALLED_STABLE_THRESHOLD_DAYS) days else null
            }

        val latestStableHasInstallableAsset =
            latestStable?.assets?.any { installer.isAssetInstallable(it.name) } == true

        return ReleaseInsights(
            stalledStableSinceDays = stalledDays,
            mergedChangelog = merged,
            mergedChangelogBaseTag = mergedBase,
            latestStableHasInstallableAsset = latestStableHasInstallableAsset,
        )
    }

    private fun toggleIncludeBetas() {
        val app = _state.value.installedApp ?: return
        val newValue = !app.includePreReleases
        toggleIncludeBetasJob?.cancel()
        toggleIncludeBetasJob =
            sceneScope.launch {
                try {
                    installedAppsRepository.setIncludePreReleases(
                        packageName = app.packageName,
                        enabled = newValue,
                    )
                    val isAnswered = tryCheckWithFreshList(app.packageName)
                    val releases = _state.value.allReleases
                    if (releases.isNotEmpty()) {
                        applyChannelToggleWithReleases(app = app, includePreReleases = newValue, releases = releases)
                    }
                    if (!isAnswered) {
                        installedAppsRepository.checkForUpdates(
                            packageName = app.packageName,
                            demand = TaskDemand.ForegroundNeeded,
                            userInitiated = true,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.warn("toggleIncludeBetas failed for ${app.packageName}: ${t.message}")
                }
            }
    }

    // Without a connection the list on screen is an old copy, and that must not decide about a known update.
    private suspend fun tryCheckWithFreshList(packageName: String): Boolean {
        val fresh =
            _state.value.repository
                ?.let { detailsRepository.getCachedReleases(it.owner.login, it.name, sourceHostParam) }
                ?.takeIf { nowEpochMs() - it.cachedAtEpochMs < RELEASES_REVALIDATE_MIN_AGE_MS }
                ?: return false
        installedAppsRepository.checkForUpdatesWithReleases(packageName, fresh.releases)
        return installedAppsRepository.getAppByPackage(packageName)?.lastCheckedAt != 0L
    }

    private fun toggleDetectAssetRebuilds() {
        val app = _state.value.installedApp ?: return
        val newValue = !app.detectAssetRebuildsInRelease
        sceneScope.launch {
            try {
                installedAppsRepository.setDetectAssetRebuildsInRelease(
                    packageName = app.packageName,
                    enabled = newValue,
                )
                val refreshed =
                    installedAppsRepository.getAppByPackage(app.packageName)
                        ?: app.copy(detectAssetRebuildsInRelease = newValue)
                _state.update { state -> state.copy(installedApp = refreshed) }
                val result =
                    runCatching { installedAppsRepository.getUpdateCheckResult(app.packageName) }
                        .getOrNull()
                if (refreshed.isRecheckPending || result?.availability is UpdateAvailability.Unknown) {
                    _events.send(DetailsEvent.OnMessage(getString(Res.string.apps_recheck_pending)))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.warn("toggleDetectAssetRebuilds failed for ${app.packageName}: ${t.message}")
                _events.send(DetailsEvent.OnMessage(getString(Res.string.apps_recheck_pending)))
            }
        }
    }

    private suspend fun applyChannelToggleWithReleases(
        app: InstalledApp,
        includePreReleases: Boolean,
        releases: List<GithubRelease>,
    ) {
        val refreshed = installedAppsRepository.getAppByPackage(app.packageName) ?: app
        val target =
            releases.updateTargetOf(refreshed)
                ?: releases.firstChannelCandidateFor(includePreReleases)
                ?: return
        val anchor =
            refreshed.installedAssetName
                ?: refreshed.latestAssetName
                ?: refreshed.pendingInstallAssetName
        val (assets, primary) = recomputeAssetsForRelease(target, refreshed, anchor)
        val category =
            if (target.isEffectivelyPreRelease()) {
                ReleaseCategory.PRE_RELEASE
            } else {
                ReleaseCategory.STABLE
            }
        val insights = computeReleaseInsights(releases, refreshed)
        whatsNewTranslationJob?.cancel()
        _state.update { state ->
            state.copy(
                installedApp = refreshed,
                selectedRelease = target,
                selectedReleaseCategory = category,
                installableAssets = assets,
                primaryAsset = primary,
                mergedChangelog = insights.mergedChangelog,
                mergedChangelogBaseTag = insights.mergedChangelogBaseTag,
                stalledStableSinceDays = insights.stalledStableSinceDays,
                latestStableHasInstallableAsset = insights.latestStableHasInstallableAsset,
                whatsNewTranslation = TranslationState(),
                whatsNewMeasuredHeightPx = null,
            )
        }
        maybeAutoTranslate(readmeBody = null, releaseDescription = target.description)
    }

    private fun List<GithubRelease>.firstChannelCandidateFor(includePreReleases: Boolean): GithubRelease? =
        if (includePreReleases) {
            firstInCategory(ReleaseCategory.ALL)
        } else {
            firstInCategory(ReleaseCategory.STABLE) ?: firstInCategory(ReleaseCategory.ALL)
        }

    private fun switchToStable() {
        val stable = _state.value.latestStableRelease() ?: return

        val (_, primary) = recomputeAssetsForRelease(stable, _state.value.installedApp)
        if (primary == null) {
            logger.warn(
                "switchToStable: stable ${stable.tagName} has no installable asset; skipping",
            )
            return
        }
        onAction(DetailsAction.SelectRelease(stable))
        onAction(DetailsAction.InstallPrimary)
    }

    private fun persistPreferredVariantOnPick(picked: GithubAsset) {
        val installedApp = _state.value.installedApp ?: return
        val installable = _state.value.installableAssets
        val fingerprint =
            AssetVariant.fingerprintFromPickedAsset(
                pickedAssetName = picked.name,
                siblingAssetCount = installable.size,
                releaseTag = _state.value.selectedRelease?.tagName,
            ) ?: return

        val serializedTokens = AssetVariant.serializeTokens(fingerprint.tokens)
        val pickedIndex = installable.indexOfFirst { it.id == picked.id }.takeIf { it >= 0 }

        val currentVariant = installedApp.preferredAssetVariant
        val currentTokens = installedApp.preferredAssetTokens
        val currentGlob = installedApp.assetGlobPattern
        val newSiblingCount = installable.size.takeIf { it > 0 }
        val sameVariant =
            if (fingerprint.variant == null && currentVariant == null) {
                true
            } else {
                fingerprint.variant?.equals(currentVariant, ignoreCase = true) == true
            }
        val isSameFingerprint =
            sameVariant &&
                serializedTokens == currentTokens &&
                fingerprint.glob == currentGlob &&
                pickedIndex == installedApp.pickedAssetIndex &&
                newSiblingCount == installedApp.pickedAssetSiblingCount

        val isFirstPin =
            currentVariant.isNullOrBlank() &&
                currentTokens.isNullOrBlank() &&
                currentGlob.isNullOrBlank()

        val shouldSave = !isSameFingerprint || installedApp.preferredVariantStale
        if (!shouldSave) return

        sceneScope.launch {
            try {
                installedAppsRepository.setPreferredVariant(
                    packageName = installedApp.packageName,
                    variant = fingerprint.variant,
                    tokens = serializedTokens,
                    glob = fingerprint.glob,
                    pickedIndex = pickedIndex,
                    siblingCount = newSiblingCount,
                )
                if (isFirstPin) {
                    val label =
                        fingerprint.variant
                            ?: fingerprint.tokens.firstOrNull()
                            ?: ""
                    val message =
                        if (label.isNotEmpty()) {
                            getString(Res.string.variant_first_pin_toast, label)
                        } else {
                            getString(Res.string.variant_first_pin_toast_generic)
                        }
                    _events.send(DetailsEvent.OnMessage(message))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(
                    "Failed to persist preferred variant for " +
                        "${installedApp.packageName}: ${e.message}",
                )
            }
        }
    }

    private fun unpinPreferredVariant() {
        val installedApp = _state.value.installedApp ?: return
        sceneScope.launch {
            try {
                installedAppsRepository.clearPreferredVariant(installedApp.packageName)
                _events.send(
                    DetailsEvent.OnMessage(getString(Res.string.variant_unpinned_toast)),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(
                    "Failed to clear preferred variant for " +
                        "${installedApp.packageName}: ${e.message}",
                )
            }
        }
    }

    private fun observeCurrentUserForBadge() {
        sceneScope.launch {
            combine(
                userSessionRepository.getUser(),
                _state
                    .map { it.repository?.owner?.login }
                    .distinctUntilChanged(),
            ) { user, ownerLogin ->
                val login = user?.username
                login != null && ownerLogin != null && ownerLogin.equals(login, ignoreCase = true)
            }.collect { isOwner ->
                _state.update { it.copy(isCurrentUserOwner = isOwner) }
            }
        }
    }

    private fun observeApkInspectCoachmark() {
        sceneScope.launch {
            val alreadyShown =
                runCatching { tweaksRepository.getApkInspectCoachmarkShown().first() }
                    .getOrDefault(true)
            if (alreadyShown) return@launch

            val firstStable = _state.first { !it.isLoading }
            val installedAtOpen =
                firstStable.installedApp?.isReallyInstalled() == true
            if (!installedAtOpen) return@launch
            _state.update { it.copy(isApkInspectCoachmarkPending = true) }
        }
    }

    private fun observeShowAllPlatforms() {
        sceneScope.launch {
            tweaksRepository.getShowAllPlatforms().collect { enabled ->
                _state.update { it.copy(showAllPlatforms = enabled) }
            }
        }
    }

    private fun observeSeedColors() {
        viewModelScope.launch {
            tweaksRepository.getDetailsSeedColorsEnabled().collect { enabled ->
                _state.update { it.copy(seedColorsEnabled = enabled) }
            }
        }
    }

    private fun observeChannelChipCoachmark() {
        sceneScope.launch {
            val alreadyShown =
                runCatching { tweaksRepository.getChannelChipCoachmarkShown().first() }
                    .getOrDefault(true)
            if (alreadyShown) return@launch

            val firstStable = _state.first { !it.isLoading }
            if (firstStable.installedApp == null) return@launch
            _state.update { it.copy(isChannelChipCoachmarkPending = true) }
        }
    }

    private data class RetryReleaseChoice(
        val selected: GithubRelease?,
        val category: ReleaseCategory,
        val deviceBuildIds: ImmutableSet<Long>,
    )

    private fun chooseRetryRelease(
        releases: List<GithubRelease>,
        previousCategory: ReleaseCategory,
    ): RetryReleaseChoice {
        val deviceBuildIds = deviceBuildReleaseIds(releases)
        val kept =
            releases.userPick()
                ?: releases.filter { it.id in deviceBuildIds }.firstInCategory(previousCategory)
                ?: releases.firstInCategory(previousCategory)
        val selected =
            kept
                ?: releases.firstOrNull { !it.isEffectivelyPreRelease() }
                ?: releases.firstOrNull()
        val category =
            when {
                kept != null -> previousCategory
                selected?.isEffectivelyPreRelease() == true -> ReleaseCategory.PRE_RELEASE
                else -> ReleaseCategory.STABLE
            }
        return RetryReleaseChoice(selected, category, deviceBuildIds)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun retryReleases() {
        val repo = _state.value.repository
        if (_state.value.isRetryingReleases || repo == null) return
        val lease = releaseWindowGate.tryAcquire(ReleaseWindowOwner.Retry) ?: return
        revalidateReleasesJob?.cancel()
        retryReleasesJob?.cancel()
        val job =
            sceneScope.launch(UserRetry) {
                val prevCategory = _state.value.selectedReleaseCategory
                _state.update { it.copy(isRetryingReleases = true, releasesLoadFailed = false) }
                try {
                    val releases =
                        detailsRepository.getAllReleases(
                            owner = repo.owner.login,
                            repo = repo.name,
                            defaultBranch = repo.defaultBranch,
                            sourceHost = sourceHostParam,
                        )
                    checkForWindowsZip(repo, releases)
                    if (!releaseWindowGate.isActive(lease)) return@launch
                    releaseWindowGate.release(lease)
                    applyRetryReleasesResult(releases, prevCategory)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: RateLimitException) {
                    if (!releaseWindowGate.isActive(lease)) return@launch
                    releaseWindowGate.release(lease)
                    _state.update { it.copy(isRetryingReleases = false, releasesLoadFailed = true) }
                } catch (t: Throwable) {
                    if (!releaseWindowGate.isActive(lease)) return@launch
                    releaseWindowGate.release(lease)
                    logger.warn("Retry failed to load releases: ${t.message}")
                    sceneScope.launch {
                        _events.send(DetailsEvent.OnMessage(getString(Res.string.releases_unavailable_temporarily)))
                    }
                    _state.update { it.copy(isRetryingReleases = false, releasesLoadFailed = true) }
                } finally {
                    releaseWindowGate.release(lease)
                }
            }
        retryReleasesJob = job
        job.invokeOnCompletion { releaseWindowGate.release(lease) }
    }

    private fun applyRetryReleasesResult(
        releases: List<GithubRelease>,
        prevCategory: ReleaseCategory,
    ) {
        val choice = chooseRetryRelease(releases, prevCategory)
        val (installable, recommended) = recomputeAssetsForRelease(choice.selected, _state.value.installedApp)
        val primary = choice.selected?.assets?.firstOrNull { it.name == pickedAssetName } ?: recommended
        val newInstalledApp =
            pickPrimaryInstalledApp(
                _state.value.installedApps,
                primary?.name,
                installable,
                releases,
                choice.selected?.tagName,
            )
        val insights = computeReleaseInsights(releases, newInstalledApp)
        _state.update {
            it.copy(
                installedApp = newInstalledApp,
                allReleases = releases,
                releasePlatforms = platformsByRelease(releases),
                deviceBuildReleaseIds = choice.deviceBuildIds,
                releaseLines = releaseLines(releases),
                releasesLoadFailed = false,
                isRetryingReleases = false,
                selectedRelease = choice.selected,
                selectedReleaseCategory = choice.category,
                installableAssets = installable,
                primaryAsset = primary,
                stalledStableSinceDays = insights.stalledStableSinceDays,
                mergedChangelog = insights.mergedChangelog,
                mergedChangelogBaseTag = insights.mergedChangelogBaseTag,
                latestStableHasInstallableAsset = insights.latestStableHasInstallableAsset,
            )
        }
        maybeAutoTranslate(readmeBody = null, releaseDescription = choice.selected?.description)
    }

    private fun List<GithubRelease>.firstInCategory(category: ReleaseCategory): GithubRelease? =
        when (category) {
            ReleaseCategory.STABLE -> firstOrNull { !it.isEffectivelyPreRelease() }
            ReleaseCategory.PRE_RELEASE -> firstOrNull { it.isEffectivelyPreRelease() }
            ReleaseCategory.ALL -> firstOrNull()
        }

    private fun recomputeAssetsForRelease(
        release: GithubRelease?,
        installedAppOverride: InstalledApp? = _state.value.installedApp,
        anchorAssetName: String? =
            _state.value.primaryAsset?.name ?: installedAppOverride?.installedAssetName,
    ): Pair<List<GithubAsset>, GithubAsset?> {
        val releaseTag = release?.tagName
        val installable =
            release
                ?.assets
                ?.filter { asset ->
                    installer.isAssetInstallable(asset.name)
                }.orEmpty()
        val windowsZips = release?.windowsBuildZips().orEmpty()
        val sameApp = assetsOfSameApp(installable, releaseTag, installedAppOverride, anchorAssetName)
        val candidates = if (windowsZips.isEmpty()) sameApp else sameApp.withoutRefusedMsix(windowsZip)

        val variantMatch =
            AssetVariant.resolvePreferredAsset(
                assets = candidates,
                pinnedVariant = installedAppOverride?.preferredAssetVariant,
                pinnedTokens = AssetVariant.deserializeTokens(installedAppOverride?.preferredAssetTokens),
                pinnedGlob = installedAppOverride?.assetGlobPattern,
                releaseTag = releaseTag,
            )
        val samePositionMatch =
            if (variantMatch == null && candidates.size == installable.size) {
                AssetVariant.resolveBySamePosition(
                    assets = installable,
                    originalIndex = installedAppOverride?.pickedAssetIndex,
                    siblingCountAtPickTime = installedAppOverride?.pickedAssetSiblingCount,
                )
            } else {
                null
            }
        val primary =
            variantMatch
                ?: samePositionMatch
                ?: installer.choosePrimaryAsset(candidates.ifEmpty { windowsZips })
        return installable to primary
    }

    private fun assetsOfSameApp(
        installable: List<GithubAsset>,
        releaseTag: String?,
        installedApp: InstalledApp?,
        anchorAssetName: String?,
    ): List<GithubAsset> {
        val filter = AssetFilter.parse(installedApp?.assetFilterRegex)?.getOrNull()
        if (filter != null) {
            val filtered = installable.filter { filter.matches(it.name) }
            if (filtered.isNotEmpty()) return filtered
        }
        return AssetOwnership.narrowToApp(
            installable,
            anchorAssetName,
            releaseTag,
            tagOfAnchor(anchorAssetName, installedApp),
        )
    }

    // The release an anchor name came from: the selection it was picked in, or the installed,
    // latest or pending version the app recorded with that name.
    private fun tagOfAnchor(
        anchorAssetName: String?,
        app: InstalledApp?,
    ): String? =
        when {
            anchorAssetName == null -> null
            anchorAssetName == _state.value.primaryAsset?.name -> _state.value.selectedRelease?.tagName
            app == null -> null
            anchorAssetName == app.installedAssetName -> app.installedVersion
            anchorAssetName == app.latestAssetName -> app.latestVersion
            anchorAssetName == app.pendingInstallAssetName -> app.pendingInstallVersion
            else -> null
        }

    private fun pickPrimaryInstalledApp(
        apps: List<InstalledApp>,
        primaryAssetName: String?,
        releaseAssets: List<GithubAsset>,
        releaseHistory: List<GithubRelease> = _state.value.allReleases,
        releaseTag: String? = null,
    ): InstalledApp? {
        if (apps.isEmpty()) return null
        if (primaryAssetName == null) {
            return apps.singleOrNull() ?: apps.firstOrNull { !it.isUpdateAvailable } ?: apps.first()
        }
        return AssetOwnership.ownerOf(primaryAssetName, apps, releaseAssets, releaseHistory, releaseTag)
    }

    private fun switchToInstalledApp(packageName: String) {
        val current = _state.value
        val app = current.installedApps.firstOrNull { it.packageName == packageName } ?: return
        val anchor = app.installedAssetName ?: app.latestAssetName ?: app.pendingInstallAssetName
        val category = current.selectedReleaseCategory
        val inCategory =
            current.allReleases.firstOwnedBy(app, category, current.installedApps, anchor)
        val release =
            inCategory
                ?: current.allReleases.firstOwnedBy(
                    app,
                    ReleaseCategory.ALL,
                    current.installedApps,
                    anchor,
                )
                ?: return
        val resolvedCategory =
            when {
                inCategory != null -> category
                release.isEffectivelyPreRelease() -> ReleaseCategory.PRE_RELEASE
                else -> ReleaseCategory.STABLE
            }
        val (installable, primary) = recomputeAssetsForRelease(release, app, anchor)
        val insights = computeReleaseInsights(current.allReleases, app)
        whatsNewTranslationJob?.cancel()

        _state.update {
            it.copy(
                installedApp = app,
                selectedRelease = release,
                selectedReleaseCategory = resolvedCategory,
                installableAssets = installable,
                primaryAsset = primary,
                isVersionPickerVisible = false,
                whatsNewTranslation = TranslationState(),
                whatsNewMeasuredHeightPx = null,
                mergedChangelog = insights.mergedChangelog,
                mergedChangelogBaseTag = insights.mergedChangelogBaseTag,
                stalledStableSinceDays = insights.stalledStableSinceDays,
                latestStableHasInstallableAsset = insights.latestStableHasInstallableAsset,
            )
        }

        maybeAutoTranslate(readmeBody = null, releaseDescription = release.description)
    }

    private fun List<GithubRelease>.firstOwnedBy(
        app: InstalledApp,
        category: ReleaseCategory,
        repoApps: List<InstalledApp>,
        anchorAssetName: String?,
    ): GithubRelease? =
        firstOrNull { release ->
            val inCategory =
                when (category) {
                    ReleaseCategory.STABLE -> !release.isEffectivelyPreRelease()
                    ReleaseCategory.PRE_RELEASE -> release.isEffectivelyPreRelease()
                    ReleaseCategory.ALL -> true
                }
            if (!inCategory) return@firstOrNull false
            val (installable, primary) = recomputeAssetsForRelease(release, app, anchorAssetName)
            primary != null &&
                pickPrimaryInstalledApp(repoApps, primary.name, installable, this, release.tagName)?.packageName ==
                app.packageName
        }

    private fun List<GithubRelease>.updateTargetOf(app: InstalledApp?): GithubRelease? {
        if (app == null || app.isRecheckPending || !app.hasActualUpdate()) return null
        return app.latestReleaseId?.let { id -> firstOrNull { it.id == id } }
            ?: firstOrNull { VersionMath.isExactSameVersion(it.tagName, app.latestVersion) }
    }

    private fun observeInstalledApp(repoId: Long) {
        observeInstalledAppJob?.cancel()
        observeInstalledAppJob =
            sceneScope.launch {
                installedAppsRepository
                    .getAppsByRepoIdAsFlow(repoId)
                    .distinctUntilChanged()
                    .collect { apps ->

                        val primaryAssetName = _state.value.primaryAsset?.name
                        val releaseAssets = _state.value.installableAssets
                        val primary =
                            if (primaryAssetName == null && !packageNameParam.isNullOrBlank()) {
                                apps.firstOrNull { it.packageName == packageNameParam }
                                    ?: pickPrimaryInstalledApp(apps, null, releaseAssets)
                            } else {
                                pickPrimaryInstalledApp(
                                    apps,
                                    primaryAssetName,
                                    releaseAssets,
                                    releaseTag = _state.value.selectedRelease?.tagName,
                                )
                            }

                        val insights = computeReleaseInsights(_state.value.allReleases, primary)
                        _state.update {
                            it.copy(
                                installedApp = primary,
                                installedApps = apps,
                                mergedChangelog = insights.mergedChangelog,
                                mergedChangelogBaseTag = insights.mergedChangelogBaseTag,
                                stalledStableSinceDays = insights.stalledStableSinceDays,
                                latestStableHasInstallableAsset =
                                    insights.latestStableHasInstallableAsset,
                            )
                        }
                    }
            }
    }

    private enum class ExternalHandoffTarget {
        ExternalInstaller,
        AppManager,
    }

    private fun installViaExternalApp() {
        launchHostedExternalDownload(ExternalHandoffTarget.ExternalInstaller)
    }

    private fun launchHostedExternalDownload(target: ExternalHandoffTarget) {
        val spec = buildExternalDownloadSpec() ?: return
        currentDownloadJob?.cancel()
        currentAssetName = spec.asset.name
        appendLog(
            assetName = spec.asset.name,
            size = spec.asset.size,
            tag = spec.releaseTag,
            result =
                when (target) {
                    ExternalHandoffTarget.ExternalInstaller -> LogResult.DownloadStarted
                    ExternalHandoffTarget.AppManager -> LogResult.PreparingForAppManager
                },
        )
        _state.update {
            it.copy(
                downloadError = null,
                installError = null,
                downloadProgressPercent = null,
                downloadStage = DownloadStage.DOWNLOADING,
                downloadedBytes = 0L,
                totalBytes = spec.asset.size,
            )
        }

        startedDownloadKey.value = spec.packageName
        // Downloads run in appScope via DownloadOrchestrator so leaving Details never cuts them;
        // only this UI observer cancels when the ViewModel is cleared.
        currentDownloadJob =
            sceneScope.launch {
                try {
                    downloadOrchestrator.enqueue(spec)
                    observeExternalHandoffEntry(
                        packageKey = spec.packageName,
                        assetName = spec.asset.name,
                        sizeBytes = spec.asset.size,
                        releaseTag = spec.releaseTag,
                        target = target,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    handleExternalHandoffFailure(
                        target = target,
                        assetName = spec.asset.name,
                        sizeBytes = spec.asset.size,
                        releaseTag = spec.releaseTag,
                        message = t.message,
                    )
                }
            }
    }

    private fun buildExternalDownloadSpec(): DownloadSpec? {
        val state = _state.value
        val packageKey = orchestratorKey()
        if (packageKey == NO_ORCHESTRATOR_KEY) return null
        val primary = state.primaryAsset
        val release = state.selectedRelease
        val repository = state.repository
        return if (primary != null && release != null && repository != null) {
            DownloadSpec(
                packageName = packageKey,
                repoOwner = repository.owner.login,
                repoName = repository.name,
                repoId = repository.id,
                sourceHost = sourceHostParam,
                repoOwnerAvatarUrl = repository.owner.avatarUrl,
                repoDescription = repository.description,
                asset = primary,
                displayAppName = repository.name,
                installPolicy = InstallPolicy.ExternalHandoff,
                releaseTag = release.tagName,
                releaseId = release.id,
                releasePublishedAt = effectivePublishedAt(release.tagName, primary),
                pickedAssetIndex = pickedAssetIndexOf(primary),
                siblingAssetCount = state.installableAssets.size,
            )
        } else {
            null
        }
    }

    private fun pickedAssetIndexOf(asset: GithubAsset): Int? =
        _state.value.installableAssets
            .indexOfFirst { it.name == asset.name }
            .takeIf { it >= 0 }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun observeExternalHandoffEntry(
        packageKey: String,
        assetName: String,
        sizeBytes: Long,
        releaseTag: String,
        target: ExternalHandoffTarget,
    ) {
        var handoffFired = false
        downloadOrchestrator
            .observe(packageKey)
            .announcingReplacedFile()
            .transformWhile { entry ->
                emit(entry)
                entry == null ||
                    entry.stage.phase == DownloadStagePhase.Live ||
                    entry.stage == OrchestratorStage.Paused
            }.collect { entry ->
                if (entry == null) {
                    _state.update { it.copy(downloadStage = DownloadStage.IDLE, downloadProgressPercent = null) }
                    currentAssetName = null
                    return@collect
                }
                _state.update {
                    it.copy(
                        downloadProgressPercent = entry.progressPercent,
                        downloadedBytes = entry.bytesDownloaded,
                        totalBytes = entry.totalBytes ?: sizeBytes,
                    )
                }
                when (entry.stage) {
                    OrchestratorStage.Queued, OrchestratorStage.Downloading -> {
                        val isQueued = entry.stage == OrchestratorStage.Queued
                        _state.update { it.copy(downloadStage = DownloadStage.DOWNLOADING, isDownloadQueued = isQueued) }
                    }

                    OrchestratorStage.Paused -> {
                        _state.update { it.copy(downloadStage = DownloadStage.PAUSED) }
                    }

                    OrchestratorStage.AwaitingInstall -> {
                        if (handoffFired) return@collect
                        handoffFired = true
                        val filePath =
                            entry.filePath ?: error("Downloaded file not found")
                        appendLog(
                            assetName = assetName,
                            size = sizeBytes,
                            tag = entry.releaseTag,
                            result = LogResult.Downloaded,
                        )
                        _state.update { it.copy(downloadStage = DownloadStage.IDLE) }
                        currentAssetName = null
                        dispatchExternalHandoff(target, filePath, assetName, sizeBytes, entry.releaseTag)
                        downloadOrchestrator.dismiss(packageKey)
                    }

                    OrchestratorStage.Failed -> {
                        handleExternalHandoffFailure(target, assetName, sizeBytes, releaseTag, explainFailure(entry))
                    }

                    OrchestratorStage.Cancelled, OrchestratorStage.Completed, OrchestratorStage.Installing -> {
                        _state.update { it.copy(downloadStage = DownloadStage.IDLE) }
                        currentAssetName = null
                    }
                }
            }
    }

    private fun dispatchExternalHandoff(
        target: ExternalHandoffTarget,
        filePath: String,
        assetName: String,
        sizeBytes: Long,
        releaseTag: String,
    ) {
        when (target) {
            ExternalHandoffTarget.ExternalInstaller -> {
                installer.openWithExternalInstaller(filePath)
                appendLog(
                    assetName = assetName,
                    size = sizeBytes,
                    tag = releaseTag,
                    result = LogResult.OpenedInExternalInstaller,
                )
            }

            ExternalHandoffTarget.AppManager -> {
                installer.openInAppManager(
                    filePath = filePath,
                    onOpenInstaller = {
                        sceneScope.launch {
                            _events.send(DetailsEvent.OnOpenRepositoryInApp(APP_MANAGER_REPO_ID))
                        }
                    },
                )
                appendLog(
                    assetName = assetName,
                    size = sizeBytes,
                    tag = releaseTag,
                    result = LogResult.OpenedInAppManager,
                )
            }
        }
    }

    private fun handleExternalHandoffFailure(
        target: ExternalHandoffTarget,
        assetName: String,
        sizeBytes: Long,
        releaseTag: String,
        message: String?,
    ) {
        val label =
            when (target) {
                ExternalHandoffTarget.ExternalInstaller -> "install with external app"
                ExternalHandoffTarget.AppManager -> "open in AppManager"
            }
        logger.error("Failed to $label: $message")
        _state.update {
            it.copy(
                downloadStage = DownloadStage.IDLE,
                installError = message,
            )
        }
        currentAssetName = null
        appendLog(
            assetName = assetName,
            size = sizeBytes,
            tag = releaseTag,
            result = Error(message),
        )
    }

    private fun openExternalInstaller() {
        val filePath = _state.value.pendingInstallFilePath
        if (filePath != null) {
            try {
                installer.openWithExternalInstaller(filePath)
                _state.value.primaryAsset?.let { asset ->
                    _state.value.selectedRelease?.let { release ->
                        appendLog(
                            assetName = asset.name,
                            size = asset.size,
                            tag = release.tagName,
                            result = LogResult.OpenedInExternalInstaller,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.error("Failed to open with external installer: ${t.message}")
                _state.value = _state.value.copy(installError = t.message)
            }
        }
        _state.value =
            _state.value.copy(
                showExternalInstallerPrompt = false,
                pendingInstallFilePath = null,
            )
    }

    private fun selectReleaseCategory(action: DetailsAction.SelectReleaseCategory) {
        val newCategory = action.category
        val filtered =
            when (newCategory) {
                ReleaseCategory.STABLE -> _state.value.allReleases.filter { !it.isEffectivelyPreRelease() }
                ReleaseCategory.PRE_RELEASE -> _state.value.allReleases.filter { it.isEffectivelyPreRelease() }
                ReleaseCategory.ALL -> _state.value.allReleases
            }
        val deviceBuildIds = _state.value.deviceBuildReleaseIds
        val newSelected = filtered.firstOrNull { it.id in deviceBuildIds } ?: filtered.firstOrNull()
        val (installable, primary) = recomputeAssetsForRelease(newSelected)
        val newInstalledApp =
            pickPrimaryInstalledApp(
                _state.value.installedApps,
                primary?.name,
                installable,
                releaseTag = newSelected?.tagName,
            )

        whatsNewTranslationJob?.cancel()
        _state.update {
            it.copy(
                installedApp = newInstalledApp,
                selectedReleaseCategory = newCategory,
                selectedRelease = newSelected,
                installableAssets = installable,
                primaryAsset = primary,
                whatsNewTranslation = TranslationState(),
            )
        }

        maybeAutoTranslate(readmeBody = null, releaseDescription = newSelected?.description)
    }

    private fun jumpToDeviceBuild() {
        val current = _state.value
        val deviceBuildIds = current.deviceBuildReleaseIds
        if (current.selectedRelease?.id in deviceBuildIds) return
        val selectedLine = current.selectedRelease?.let { current.releaseLines[it.id] }
        val targets =
            current.allReleases.filter {
                it.id in deviceBuildIds && (selectedLine == null || current.releaseLines[it.id] == selectedLine)
            }
        val inCategory = targets.firstInCategory(current.selectedReleaseCategory)
        when {
            inCategory != null -> {
                onAction(DetailsAction.SelectRelease(inCategory))
            }

            targets.isNotEmpty() -> {
                onAction(DetailsAction.SelectReleaseCategory(ReleaseCategory.ALL))
                onAction(DetailsAction.SelectRelease(targets.first()))
            }
        }
    }

    private fun releaseLines(releases: List<GithubRelease>): ImmutableMap<Long, String> =
        if (ReleaseLines.isMultiLine(releases)) {
            releases.associate { it.id to ReleaseLines.of(it.tagName) }.toImmutableMap()
        } else {
            persistentMapOf()
        }

    private fun platformsByRelease(releases: List<GithubRelease>): ImmutableMap<Long, Set<DiscoveryPlatform>> =
        releases
            .associate { release ->
                val zipPlatform = DiscoveryPlatform.Windows.takeIf { release.windowsBuildZips().isNotEmpty() }
                release.id to release.platforms() + setOfNotNull(zipPlatform)
            }.toImmutableMap()

    private fun deviceBuildReleaseIds(releases: List<GithubRelease>): ImmutableSet<Long> =
        releases
            .filter { release ->
                release.assets.any { installer.isAssetInstallable(it.name) } || release.windowsBuildZips().isNotEmpty()
            }.map { it.id }
            .toImmutableSet()

    // Empty until the server has confirmed the repo: a name alone says little about a ZIP.
    private fun GithubRelease.windowsBuildZips(): List<GithubAsset> = windowsZip?.let { windowsZipsIn(this, it) }.orEmpty()

    private suspend fun checkForWindowsZip(
        repo: GithubRepoSummary,
        releases: List<GithubRelease>,
    ) {
        if (platform != Platform.WINDOWS || sourceHostParam != null || windowsZip != null) return
        if (hasCurrentInstaller(releases) || releases.none { likelyWindowsZips(it.assets).isNotEmpty() }) return
        val answer = withTimeoutOrNull(WINDOWS_ZIP_WAIT) { detailsRepository.getWindowsZip(repo.owner.login, repo.name) }
        if (answer?.isSuccess == true) {
            windowsZip = answer.getOrNull()
        } else {
            askForWindowsZipAgain(repo)
        }
    }

    // The page is shown without the answer when the server is slow or still has to open the files.
    private fun askForWindowsZipAgain(repo: GithubRepoSummary) {
        if (windowsZipRetryJob?.isActive == true) return
        windowsZipRetryJob =
            sceneScope.launch {
                repeat(WINDOWS_ZIP_RETRIES) {
                    delay(WINDOWS_ZIP_RETRY_DELAY)
                    val answer = detailsRepository.getWindowsZip(repo.owner.login, repo.name)
                    if (answer.isSuccess) {
                        windowsZip = answer.getOrNull()
                        if (windowsZip != null) showWindowsZip()
                        return@launch
                    }
                }
            }
    }

    private fun showWindowsZip() {
        val releases = _state.value.allReleases
        val deviceBuildIds = deviceBuildReleaseIds(releases)
        val newestBuild =
            releases
                .filter { it.id in deviceBuildIds }
                .firstInCategory(_state.value.selectedReleaseCategory)
                .takeUnless { hasUserPickedRelease }
        showReleases(releases, newestBuild)
    }

    private fun showReleases(
        releases: List<GithubRelease>,
        target: GithubRelease? = null,
    ) {
        val previousSelectedId = _state.value.selectedRelease?.id
        _state.update { it.withFreshReleases(releases, target) }
        if (_state.value.selectedRelease?.id != previousSelectedId) {
            whatsNewTranslationJob?.cancel()
            maybeAutoTranslate(
                readmeBody = null,
                releaseDescription = _state.value.selectedRelease?.description,
            )
        }
    }

    private fun openAppManager() {
        launchHostedExternalDownload(ExternalHandoffTarget.AppManager)
    }

    private fun openObtainium() {
        _state.value.repository?.let { repo ->
            installer.openInObtainium(
                repoUrl = repo.htmlUrl,
                onOpenInstaller = {
                    sceneScope.launch {
                        _events.send(
                            DetailsEvent.OnOpenRepositoryInApp(OBTAINIUM_REPO_ID),
                        )
                    }
                },
            )
        }
    }

    private fun openApp() {
        val installedApp = _state.value.installedApp ?: return
        val launched = installer.openApp(installedApp.packageName)
        if (!launched) {
            sceneScope.launch {
                _events.send(
                    DetailsEvent.OnMessage(
                        getString(
                            Res.string.failed_to_open_app,
                            installedApp.appName,
                        ),
                    ),
                )
            }
        }
    }

    private fun update() {
        val installedApp = _state.value.installedApp
        val selectedRelease = _state.value.selectedRelease

        // The button's own rule, so a tap always does what its label says.
        val canUpdate =
            resolveSmartInstallCtaState(_state.value.toView(), _state.value.primaryAsset).showUpdateAffordance
        if (installedApp != null && selectedRelease != null && canUpdate) {
            val latestAsset =
                _state.value.primaryAsset
                    ?: _state.value.installableAssets.firstOrNull {
                        it.name == installedApp.latestAssetName
                    }
                    ?: _state.value.installableAssets.firstOrNull {
                        it.name == installedApp.installedAssetName
                    }

            if (latestAsset != null) {
                installAsset(
                    downloadUrl = latestAsset.downloadUrl,
                    assetName = latestAsset.name,
                    sizeBytes = latestAsset.size,
                    releaseTag = selectedRelease.tagName,
                    isUpdate = true,
                )
            }
        }
    }

    private fun share() {
        sceneScope.launch {
            _state.value.repository?.let { repo ->
                runCatching {
                    // The website only opens GitHub repos.
                    val link = if (repo.sourceHost == null) "https://github-store.org/app?repo=${repo.fullName}" else repo.htmlUrl
                    shareManager.shareText(link)
                }.onFailure { t ->
                    logger.error("Failed to share link: ${t.message}")
                    _events.send(
                        DetailsEvent.OnMessage(getString(Res.string.failed_to_share_link)),
                    )
                    return@launch
                }

                if (platform != Platform.ANDROID) {
                    _events.send(DetailsEvent.OnMessage(getString(Res.string.link_copied_to_clipboard)))
                }
            }
        }
    }

    private fun toggleFavourite() {
        val repo = _state.value.repository ?: return
        favouriteTouched = true
        sceneScope.launch {
            try {
                val selectedRelease = _state.value.selectedRelease

                val favoriteRepo =
                    FavoriteRepo(
                        repoId = repo.id,
                        repoName = repo.name,
                        repoOwner = repo.owner.login,
                        repoOwnerAvatarUrl = repo.owner.avatarUrl,
                        repoDescription = repo.description,
                        primaryLanguage = repo.language,
                        repoUrl = repo.htmlUrl,
                        latestVersion = selectedRelease?.tagName,
                        latestReleaseUrl = selectedRelease?.htmlUrl,
                        addedAt = System.now().toEpochMilliseconds(),
                        lastSyncedAt = System.now().toEpochMilliseconds(),
                    )

                favouritesRepository.toggleFavorite(favoriteRepo)

                val newFavoriteState = favouritesRepository.isFavoriteSync(repo.id)
                _state.value = _state.value.copy(isFavourite = newFavoriteState)

                _events.send(
                    element =
                        DetailsEvent.OnMessage(
                            message =
                                getString(
                                    resource =
                                        if (newFavoriteState) {
                                            Res.string.added_to_favourites
                                        } else {
                                            Res.string.removed_from_favourites
                                        },
                                ),
                        ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.error("Failed to toggle favorite: ${t.message}")
            }
        }
    }

    private fun toggleStar() {
        val repo = _state.value.repository?.takeIf { it.supportsGitHubStars } ?: return
        val opKey = "star:${repo.owner.login}/${repo.name}"
        if (writeRunner.isInFlight(opKey) || !starTogglePending.compareAndSet(false, true)) return
        sceneScope.launch {
            try {
                if (!userSessionRepository.isCurrentlyUserLoggedIn()) {
                    _events.send(DetailsEvent.OnMessage(getString(Res.string.star_sign_in_required)))
                    return@launch
                }
                starCheckJob?.cancel()
                val previousStarred = _state.value.isStarred
                val target = !previousStarred
                starredTouched = true
                _state.update { it.copy(isStarred = target) }
                submitStarWrite(repo, opKey, target, previousStarred)
            } finally {
                starTogglePending.set(false)
            }
        }
    }

    private fun submitStarWrite(
        repo: GithubRepoSummary,
        opKey: String,
        target: Boolean,
        previousStarred: Boolean,
    ) {
        writeRunner.submit(
            key = opKey,
            block = { starredRepository.setStarred(repo.owner.login, repo.name, target) },
            onOutcome = { outcome ->
                when (outcome) {
                    is WriteOutcome.Succeeded -> {
                        _events.trySend(
                            DetailsEvent.OnMessage(
                                getString(if (target) Res.string.star_added else Res.string.star_removed),
                            ),
                        )
                        try {
                            starredRepository.syncStarredRepos(forceRefresh = true)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            logger.warn("Post-star sync failed: ${t.message}")
                        }
                    }

                    WriteOutcome.AlreadyInFlight -> {
                        _state.update { it.copy(isStarred = previousStarred) }
                    }

                    is WriteOutcome.TimedOut -> {
                        _state.update { it.copy(isStarred = previousStarred) }
                        _events.trySend(DetailsEvent.OnMessage(getString(Res.string.star_update_failed)))
                    }

                    is WriteOutcome.Failed -> {
                        logger.warn("Star update failed: ${outcome.error.message}")
                        _state.update { it.copy(isStarred = previousStarred) }
                        _events.trySend(
                            DetailsEvent.OnMessage(outcome.error.toLoadErrorMessage(outcome.error.starErrorResource())),
                        )
                    }
                }
            },
        )
    }

    private fun pauseCurrentDownload() {
        val packageKey = currentDownloadKey()
        sceneScope.launch {
            try {
                downloadOrchestrator.cancel(packageKey)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.error("Failed to pause orchestrator download: ${t.message}")
            }
        }
    }

    private fun resumeCurrentDownload() {
        val packageKey = currentDownloadKey()
        sceneScope.launch {
            try {
                downloadOrchestrator.resume(packageKey)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.error("Failed to resume orchestrator download: ${t.message}")
            }
        }
    }

    private fun discardCurrentDownload() {
        currentDownloadJob?.cancel()
        currentDownloadJob = null

        val packageKey = currentDownloadKey()
        sceneScope.launch {
            try {
                downloadOrchestrator.discard(packageKey)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.error("Failed to discard orchestrator download: ${t.message}")
            }
        }

        val assetName = currentAssetName
        if (assetName != null) {
            val releaseTag = _state.value.selectedRelease?.tagName ?: ""
            val totalSize = _state.value.totalBytes ?: _state.value.downloadedBytes
            appendLog(
                assetName = assetName,
                tag = releaseTag,
                size = totalSize,
                result = LogResult.Cancelled,
            )
            logger.debug("Download discarded via orchestrator: $assetName")
        }

        currentAssetName = null
        _state.value =
            _state.value.copy(
                downloadProgressPercent = null,
                downloadStage = DownloadStage.IDLE,
            )
    }

    private fun uninstallApp() {
        val installedApp = _state.value.installedApp ?: return
        uninstallPackage(installedApp.packageName)
    }

    private fun uninstallPackage(packageName: String) {
        logger.debug("Uninstalling app: $packageName")
        sceneScope.launch {
            try {
                installer.uninstall(packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to request uninstall for $packageName: ${e.message}")
                _events.send(
                    DetailsEvent.OnMessage(
                        getString(Res.string.failed_to_uninstall, packageName),
                    ),
                )
            }
        }
    }

    private fun install(ignoreDowngrade: Boolean = false) {
        val primary = _state.value.primaryAsset
        val release = _state.value.selectedRelease
        val installedApp = _state.value.installedApp

        if (primary != null && release != null) {
            if (isArchiveAsset(primary.name)) {
                saveArchive(primary, release.tagName)
                return
            }

            if (!ignoreDowngrade && installedApp != null && isDowngrade(installedApp, release.tagName)) {
                _state.update {
                    it.copy(
                        downgradeWarning =
                            DowngradeWarning(
                                packageName = installedApp.packageName,
                                currentVersion = installedApp.installedVersion,
                                targetVersion = release.tagName,
                            ),
                    )
                }
                return
            }

            // The parked download belongs to a tracked row; saving it as a new app would reset its settings.
            val installsParkedBuild =
                installedApp?.isPendingInstall == true &&
                    installedApp.pendingInstallVersion == release.tagName &&
                    installedApp.pendingInstallAssetName == primary.name

            installAsset(
                downloadUrl = primary.downloadUrl,
                assetName = primary.name,
                sizeBytes = primary.size,
                releaseTag = release.tagName,
                isUpdate = installsParkedBuild,
                allowDowngrade = ignoreDowngrade,
            )
        }
    }

    private fun isDowngrade(
        installedApp: InstalledApp,
        releaseTag: String,
    ): Boolean {
        val parkedVersion = installedApp.pendingInstallVersion
        // An install started here records its version at once, so while it is pending that version proves nothing.
        val installedVersionIsReal =
            !installedApp.isPendingInstall ||
                (parkedVersion != null && parkedVersion != installedApp.installedVersion)
        return platform == Platform.ANDROID &&
            installedVersionIsReal &&
            VersionHelper.normalizeVersion(releaseTag) != VersionHelper.normalizeVersion(installedApp.installedVersion) &&
            VersionHelper.isDowngradeVersion(
                candidate = releaseTag,
                current = installedApp.installedVersion,
                allReleases = _state.value.allReleases,
            )
    }

    private fun saveArchive(
        archive: GithubAsset,
        releaseTag: String,
    ) {
        val repository = _state.value.repository ?: return
        val packageKey = orchestratorKey()
        currentDownloadJob?.cancel()
        startedDownloadKey.value = packageKey
        currentAssetName = archive.name
        appendLog(
            assetName = archive.name,
            size = archive.size,
            tag = releaseTag,
            result = LogResult.DownloadStarted,
        )
        viewModelScope.launch {
            downloadOrchestrator.enqueue(
                DownloadSpec(
                    packageName = packageKey,
                    repoOwner = repository.owner.login,
                    repoName = repository.name,
                    repoId = repository.id,
                    sourceHost = sourceHostParam,
                    repoOwnerAvatarUrl = repository.owner.avatarUrl,
                    repoDescription = repository.description,
                    asset = archive,
                    displayAppName = repository.name,
                    installPolicy = InstallPolicy.SaveOnly,
                    releaseTag = releaseTag,
                ),
            )
        }
    }

    private suspend fun reportSavedArchive(entry: OrchestratedDownload) {
        val savedPath = entry.filePath.takeIf { entry.stage == OrchestratorStage.Completed }
        if (savedPath == null && entry.stage != OrchestratorStage.Failed) return
        // The combined flow can deliver an entry that was dismissed meanwhile, which would repeat the message.
        if (downloadOrchestrator.downloads.value[entry.packageName]?.id != entry.id) return

        downloadOrchestrator.dismiss(entry.packageName)
        currentAssetName = null
        appendLog(
            assetName = entry.assetName,
            size = entry.assetSize,
            tag = entry.releaseTag,
            result = if (savedPath != null) LogResult.Downloaded else Error(getString(entry.failureCode.downloadFailureResource())),
        )
        val message =
            if (savedPath != null) {
                getString(Res.string.archive_saved, savedPath)
            } else {
                getString(Res.string.archive_save_failed, entry.assetName)
            }
        _events.send(DetailsEvent.OnMessage(message))
    }

    private fun overrideSigningKeyWarning() {
        val warning = _state.value.signingKeyWarning ?: return
        dismissDowngradeWarning()
        currentDownloadJob?.cancel()
        currentDownloadJob =
            sceneScope.launch {
                _state.update { it.copy(signingKeyWarning = null, downloadStage = DownloadStage.INSTALLING) }
                try {
                    val ext = warning.pendingAssetName.substringAfterLast('.', "").lowercase()
                    if (platform == Platform.ANDROID) {
                        executeAndroidInstallWithPreStaging(
                            apkInfo = warning.pendingApkInfo,
                            filePath = warning.pendingFilePath,
                            ext = ext,
                            assetName = warning.pendingAssetName,
                            downloadUrl = warning.pendingDownloadUrl,
                            sizeBytes = warning.pendingSizeBytes,
                            releaseTag = warning.pendingReleaseTag,
                            isUpdate = warning.pendingIsUpdate,
                        )
                    } else {
                        installer.install(warning.pendingFilePath, ext)
                        downloadOrchestrator.dismiss(currentDownloadKey())
                        downloadOrchestrator.dismiss(warning.pendingApkInfo.packageName)
                    }
                    _state.value = _state.value.copy(downloadStage = DownloadStage.IDLE)
                    currentAssetName = null
                    appendLog(
                        assetName = warning.pendingAssetName,
                        size = warning.pendingSizeBytes,
                        tag = warning.pendingReleaseTag,
                        result = if (warning.pendingIsUpdate) LogResult.Updated else LogResult.Installed,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.error("Install after override failed: ${t.message}")
                    _state.value = _state.value.copy(downloadStage = DownloadStage.IDLE, installError = t.message)
                    currentAssetName = null
                    showInstallFailure(t.installFailureReason)
                }
            }
    }

    private fun dismissDowngradeWarning() {
        _state.update {
            it.copy(
                downgradeWarning = null,
            )
        }
    }

    // A held download that was turned down would show up as failed in the Library once the page is left.
    private fun dropDeclinedDownload() {
        val key = orchestratorKey()
        if (downloadOrchestrator.downloads.value[key]?.gateConflict != null) {
            downloadOrchestrator.dismiss(key)
        }
    }

    private data class DetailsInstallRequest(
        val isUpdate: Boolean,
        val allowDowngrade: Boolean = false,
    )

    private data class DetailsInstallPayload(
        val downloadUrl: String,
        val assetName: String,
        val sizeBytes: Long,
        val releaseTag: String,
        val request: DetailsInstallRequest,
    )

    private sealed interface ApkGateOutcome {
        data class Proceed(
            val apkInfo: ApkPackageInfo?,
        ) : ApkGateOutcome

        data object Blocked : ApkGateOutcome
    }

    private fun installAsset(
        downloadUrl: String,
        assetName: String,
        sizeBytes: Long,
        releaseTag: String,
        isUpdate: Boolean = false,
        allowDowngrade: Boolean = false,
    ) {
        currentDownloadJob?.cancel()
        val packageKey = orchestratorKey()
        val asset = _state.value.primaryAsset
        val repository = _state.value.repository
        if (asset == null || repository == null) {
            logger.warn("installAsset called with missing primaryAsset/repository")
            return
        }
        currentAssetName = assetName
        val payload =
            DetailsInstallPayload(
                downloadUrl = downloadUrl,
                assetName = assetName,
                sizeBytes = sizeBytes,
                releaseTag = releaseTag,
                request = DetailsInstallRequest(isUpdate = isUpdate, allowDowngrade = allowDowngrade),
            )

        val parkedFilePath = parkedFilePathIfMatches(releaseTag, assetName)
        if (parkedFilePath != null) {
            launchParkedInstall(parkedFilePath, payload)
            return
        }

        appendLog(
            assetName = assetName,
            size = sizeBytes,
            tag = releaseTag,
            result = if (isUpdate) LogResult.UpdateStarted else LogResult.DownloadStarted,
        )
        launchOrchestratedInstall(packageKey, repository, asset, payload)
    }

    private fun launchParkedInstall(
        parkedFilePath: String,
        payload: DetailsInstallPayload,
    ) {
        logger.debug("Reusing parked file for ${payload.releaseTag} / ${payload.assetName}")
        currentDownloadJob =
            sceneScope.launch {
                try {
                    appendLog(
                        assetName = payload.assetName,
                        size = payload.sizeBytes,
                        tag = payload.releaseTag,
                        result = LogResult.Downloaded,
                    )
                    installAsset(
                        request = payload.request,
                        filePath = parkedFilePath,
                        assetName = payload.assetName,
                        downloadUrl = payload.downloadUrl,
                        sizeBytes = payload.sizeBytes,
                        releaseTag = payload.releaseTag,
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.error("Install of parked file failed: ${t.message}")
                    _state.value =
                        _state.value.copy(
                            downloadStage = DownloadStage.IDLE,
                            installError = t.message,
                        )
                    currentAssetName = null
                    appendLog(
                        assetName = payload.assetName,
                        size = payload.sizeBytes,
                        tag = payload.releaseTag,
                        result = Error(t.message),
                    )
                    showInstallFailure(t.installFailureReason)
                }
            }
    }

    private suspend fun resolveForegroundInstallPolicy(): InstallPolicy {
        val installerType =
            try {
                tweaksRepository.getInstallerType().first()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                InstallerType.DEFAULT
            }
        return when {
            platform != Platform.ANDROID -> InstallPolicy.AlwaysInstall
            installerType == InstallerType.SHIZUKU -> InstallPolicy.AlwaysInstall
            installerType == InstallerType.DHIZUKU -> InstallPolicy.AlwaysInstall
            else -> InstallPolicy.InstallWhileForeground
        }
    }

    private fun launchOrchestratedInstall(
        packageKey: String,
        repository: GithubRepoSummary,
        asset: GithubAsset,
        payload: DetailsInstallPayload,
    ) {
        startedDownloadKey.value = packageKey
        currentDownloadJob =
            sceneScope.launch {
                try {
                    downloadOrchestrator.enqueue(
                        DownloadSpec(
                            packageName = packageKey,
                            repoOwner = repository.owner.login,
                            repoName = repository.name,
                            repoId = repository.id,
                            sourceHost = sourceHostParam,
                            repoOwnerAvatarUrl = repository.owner.avatarUrl,
                            repoDescription = repository.description,
                            asset = asset,
                            displayAppName = repository.name,
                            installPolicy = resolveForegroundInstallPolicy(),
                            releaseTag = payload.releaseTag,
                            releaseId = findReleaseForTag(payload.releaseTag)?.id,
                            releasePublishedAt = effectivePublishedAt(payload.releaseTag, asset),
                            enforceTargetPackage = payload.request.isUpdate,
                            allowDowngrade = payload.request.allowDowngrade,
                            pickedAssetIndex = pickedAssetIndexOf(asset),
                            siblingAssetCount = _state.value.installableAssets.size,
                        ),
                    )

                    _state.value =
                        _state.value.copy(
                            downloadError = null,
                            installError = null,
                            downloadProgressPercent = null,
                            downloadStage = DownloadStage.DOWNLOADING,
                            downloadedBytes = 0L,
                            totalBytes = payload.sizeBytes,
                            attestationStatus = AttestationStatus.UNCHECKED,
                        )

                    observeOrchestratorEntry(packageKey = packageKey, payload = payload)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.error("Install failed: ${t.message}")
                    t.printStackTrace()
                    _state.value =
                        _state.value.copy(
                            downloadStage = DownloadStage.IDLE,
                            installError = t.message,
                        )
                    currentAssetName = null
                    appendLog(
                        assetName = payload.assetName,
                        size = payload.sizeBytes,
                        tag = payload.releaseTag,
                        result = Error(t.message),
                    )
                }
            }
    }

    private fun parkedFilePathIfMatches(
        releaseTag: String,
        assetName: String,
    ): String? {
        val installedApp = _state.value.installedApp ?: return null
        if (!installedApp.isPendingInstall || installedApp.isParkedBuildRepublished) return null
        val parkedPath = installedApp.pendingInstallFilePath ?: return null
        val parkedVersion = installedApp.pendingInstallVersion ?: return null
        val parkedAsset = installedApp.pendingInstallAssetName ?: return null
        if (parkedVersion != releaseTag) return null
        if (parkedAsset != assetName) return null

        return try {
            val file = File(parkedPath)
            if (file.exists() && file.length() > 0) parkedPath else null
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warn("Failed to stat parked install file: ${t.message}")
            null
        }
    }

    private fun orchestratorKey(state: RawDetailsState = _state.value): String {
        val packageName = state.installedApp?.packageName
        if (packageName != null) return packageName
        val owner = state.repository?.owner?.login ?: return NO_ORCHESTRATOR_KEY
        val name = state.repository.name
        return "$owner/$name"
    }

    private fun currentDownloadKey(): String {
        val startedKey = startedDownloadKey.value ?: return orchestratorKey()
        return if (startedKey in downloadOrchestrator.downloads.value) startedKey else orchestratorKey()
    }

    private fun observeOrchestratorForDisplay() {
        sceneScope.launch {
            combine(
                downloadOrchestrator.downloads,
                _state.map { orchestratorKey(it) }.distinctUntilChanged(),
                startedDownloadKey,
                localDownloadJob,
            ) { downloads, pageKey, startedKey, job ->
                val packageKey = startedKey?.takeIf { it in downloads } ?: pageKey
                Triple(downloads[packageKey], packageKey, job)
            }.collect { (entry, packageKey, job) ->
                if (packageKey == NO_ORCHESTRATOR_KEY) return@collect
                if (job?.isActive == true) return@collect
                mirrorOrchestratorStage(entry)
                if (entry != null && entry.installPolicy == InstallPolicy.SaveOnly) reportSavedArchive(entry)
            }
        }
    }

    private fun observeHandedOffInstall() {
        sceneScope.launch {
            downloadOrchestrator.downloads.collect { downloads ->
                val entry = handedOffPackage?.let { downloads[it] } ?: return@collect
                val reason = entry.installFailureReason ?: return@collect
                handedOffPackage = null
                appendLog(
                    assetName = entry.assetName,
                    size = entry.assetSize,
                    tag = entry.releaseTag,
                    result = Error(entry.errorMessage),
                )
                showInstallFailure(reason)
            }
        }
    }

    private suspend fun showInstallFailure(reason: InstallFailureReason) {
        _events.send(DetailsEvent.OnMessage(getString(reason.messageResource)))
    }

    private fun mirrorOrchestratorStage(entry: OrchestratedDownload?) {
        _state.update { current ->
            when (entry?.stage) {
                OrchestratorStage.Queued,
                OrchestratorStage.Downloading,
                -> {
                    current.copy(
                        downloadStage = DownloadStage.DOWNLOADING,
                        isDownloadQueued = entry.stage == OrchestratorStage.Queued,
                        downloadProgressPercent = entry.progressPercent,
                        downloadedBytes = entry.bytesDownloaded,
                        totalBytes = entry.totalBytes ?: current.totalBytes,
                    )
                }

                OrchestratorStage.Paused -> {
                    current.copy(
                        downloadStage = DownloadStage.PAUSED,
                        downloadProgressPercent = entry.progressPercent,
                        downloadedBytes = entry.bytesDownloaded,
                        totalBytes = entry.totalBytes ?: current.totalBytes,
                    )
                }

                OrchestratorStage.Installing -> {
                    current.copy(downloadStage = DownloadStage.INSTALLING)
                }

                null,
                OrchestratorStage.AwaitingInstall,
                OrchestratorStage.Completed,
                OrchestratorStage.Cancelled,
                OrchestratorStage.Failed,
                -> {
                    val isResting =
                        current.downloadStage == DownloadStage.IDLE &&
                            current.downloadProgressPercent == null &&
                            current.totalBytes == null
                    if (isResting) {
                        current
                    } else {
                        current.copy(
                            downloadStage = DownloadStage.IDLE,
                            downloadProgressPercent = null,
                            downloadedBytes = 0L,
                            totalBytes = null,
                        )
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun observeOrchestratorEntry(
        packageKey: String,
        payload: DetailsInstallPayload,
    ) {
        var installFired = false
        downloadOrchestrator
            .observe(packageKey)
            .announcingReplacedFile()
            .transformWhile { entry ->
                emit(entry)
                entry == null ||
                    entry.stage.phase == DownloadStagePhase.Live ||
                    entry.stage.phase == DownloadStagePhase.Installing ||
                    entry.stage == OrchestratorStage.Paused
            }.collect { entry ->
                if (entry == null) {
                    resetOnNullOrchestratorEntry()
                    return@collect
                }
                _state.value =
                    _state.value.copy(
                        downloadProgressPercent = entry.progressPercent,
                        downloadedBytes = entry.bytesDownloaded,
                        totalBytes = entry.totalBytes ?: payload.sizeBytes,
                    )
                val shouldContinue =
                    handleOrchestratorStage(
                        packageKey = packageKey,
                        entry = entry,
                        payload = payload,
                        shouldFireInstall = !installFired,
                        markInstallFired = { installFired = true },
                    )
                if (!shouldContinue) return@collect
            }
    }

    private fun Flow<OrchestratedDownload?>.announcingReplacedFile(): Flow<OrchestratedDownload?> {
        var announced = false
        return onEach { entry ->
            if (!announced && entry?.isFileReplaced == true) {
                announced = true
                _events.send(DetailsEvent.OnMessage(getString(Res.string.download_file_replaced)))
            }
        }
    }

    // Says why the download failed and offers sign-in when only GitHub itself could name the current file.
    private suspend fun explainFailure(entry: OrchestratedDownload): String? {
        val installReason = entry.installFailureReason
        if (installReason != null || entry.gateConflict != null) return installReason?.let { getString(it.messageResource) }
        val explanation = getString(entry.failureCode.downloadFailureResource())
        if (entry.failureCode == FailureCode.AuthRequired) {
            _state.update { it.copy(accessNotice = GatewayAccessNotice.AuthRequired) }
        }
        _events.send(DetailsEvent.OnMessage(explanation))
        return explanation
    }

    private fun resetOnNullOrchestratorEntry() {
        if (_state.value.downloadStage != DownloadStage.IDLE) {
            _state.value =
                _state.value.copy(
                    downloadStage = DownloadStage.IDLE,
                    downloadProgressPercent = null,
                )
        }
        currentAssetName = null
    }

    private suspend fun handleOrchestratorStage(
        packageKey: String,
        entry: OrchestratedDownload,
        payload: DetailsInstallPayload,
        shouldFireInstall: Boolean,
        markInstallFired: () -> Unit,
    ): Boolean =
        when (entry.stage) {
            OrchestratorStage.Queued,
            OrchestratorStage.Downloading,
            -> {
                _state.value =
                    _state.value.copy(
                        downloadStage = DownloadStage.DOWNLOADING,
                        isDownloadQueued = entry.stage == OrchestratorStage.Queued,
                    )
                true
            }

            OrchestratorStage.Installing -> {
                _state.value = _state.value.copy(downloadStage = DownloadStage.INSTALLING)
                true
            }

            OrchestratorStage.Paused -> {
                _state.value = _state.value.copy(downloadStage = DownloadStage.PAUSED)
                true
            }

            OrchestratorStage.AwaitingInstall -> {
                if (shouldFireInstall) {
                    markInstallFired()
                    handleAwaitingInstallStage(packageKey, entry, payload)
                }
                true
            }

            OrchestratorStage.Completed -> {
                handleCompletedOrchestratorStage(packageKey, entry, payload)
                false
            }

            OrchestratorStage.Cancelled -> {
                handleCancelledOrchestratorStage(payload)
                false
            }

            OrchestratorStage.Failed -> {
                handleFailedOrchestratorStage(packageKey, entry, payload)
                false
            }
        }

    private suspend fun handleAwaitingInstallStage(
        packageKey: String,
        entry: OrchestratedDownload,
        payload: DetailsInstallPayload,
    ) {
        val filePath = entry.filePath ?: return
        _state.value = _state.value.copy(downloadStage = DownloadStage.VERIFYING)
        appendLog(
            assetName = payload.assetName,
            size = payload.sizeBytes,
            tag = payload.releaseTag,
            result = LogResult.Downloaded,
        )
        try {
            installAsset(
                request = payload.request,
                filePath = filePath,
                assetName = payload.assetName,
                downloadUrl = entry.downloadUrl,
                sizeBytes = payload.sizeBytes,
                releaseTag = entry.releaseTag,
            )
            if (_state.value.signingKeyWarning == null && _state.value.downgradeWarning == null) {
                downloadOrchestrator.dismiss(packageKey)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.error("Foreground install failed: ${t.message}")
            _state.value =
                _state.value.copy(
                    downloadStage = DownloadStage.IDLE,
                    installError = t.message,
                )
            appendLog(
                assetName = payload.assetName,
                size = payload.sizeBytes,
                tag = payload.releaseTag,
                result = Error(t.message),
            )
            showInstallFailure(t.installFailureReason)
        }
    }

    private suspend fun handleCompletedOrchestratorStage(
        packageKey: String,
        entry: OrchestratedDownload,
        payload: DetailsInstallPayload,
    ) {
        val resolvedOutcome = entry.installOutcome ?: InstallOutcome.COMPLETED
        val isCompleted = resolvedOutcome == InstallOutcome.COMPLETED
        _state.value = _state.value.copy(downloadStage = DownloadStage.IDLE)
        currentAssetName = null
        appendLog(
            assetName = payload.assetName,
            size = payload.sizeBytes,
            tag = payload.releaseTag,
            result =
                when {
                    !isCompleted -> LogResult.Downloaded
                    payload.request.isUpdate -> LogResult.Updated
                    else -> LogResult.Installed
                },
        )
        if (platform == Platform.ANDROID) {
            syncCompletedOrchestratorInstall(
                entry = entry,
                assetName = payload.assetName,
                sizeBytes = payload.sizeBytes,
                isUpdate = payload.request.isUpdate,
                isCompleted = isCompleted,
            )
        }
        if (!isCompleted) handedOffPackage = _state.value.installedApp?.packageName
        if (isCompleted && _state.value.signingKeyWarning == null) {
            downloadOrchestrator.dismiss(packageKey)
        }
    }

    private fun handleCancelledOrchestratorStage(payload: DetailsInstallPayload) {
        _state.value =
            _state.value.copy(
                downloadStage = DownloadStage.IDLE,
                downloadProgressPercent = null,
            )
        currentAssetName = null
        appendLog(
            assetName = payload.assetName,
            size = payload.sizeBytes,
            tag = payload.releaseTag,
            result = LogResult.Cancelled,
        )
    }

    private suspend fun handleFailedOrchestratorStage(
        packageKey: String,
        entry: OrchestratedDownload,
        payload: DetailsInstallPayload,
    ) {
        val message = explainFailure(entry)
        _state.value =
            _state.value.copy(
                downloadStage = DownloadStage.IDLE,
                downloadError = message,
            )
        currentAssetName = null
        appendLog(
            assetName = payload.assetName,
            size = payload.sizeBytes,
            tag = payload.releaseTag,
            result = Error(message),
        )
        downloadOrchestrator.dismiss(packageKey)
        entry.installFailureReason?.let { showInstallFailure(it) }
    }

    private suspend fun installAsset(
        request: DetailsInstallRequest,
        filePath: String,
        assetName: String,
        downloadUrl: String,
        sizeBytes: Long,
        releaseTag: String,
    ) {
        val isUpdate = request.isUpdate
        _state.value = _state.value.copy(downloadStage = DownloadStage.INSTALLING)

        val ext = assetName.substringAfterLast('.', "").lowercase()
        val payload =
            DetailsInstallPayload(
                downloadUrl = downloadUrl,
                assetName = assetName,
                sizeBytes = sizeBytes,
                releaseTag = releaseTag,
                request = request,
            )
        val validatedApkInfo =
            if (ext == "apk") {
                when (val gate = validateAndGateApk(filePath, payload)) {
                    ApkGateOutcome.Blocked -> return
                    is ApkGateOutcome.Proceed -> gate.apkInfo
                }
            } else {
                null
            }

        if (platform == Platform.ANDROID && validatedApkInfo != null) {
            executeAndroidInstallWithPreStaging(
                apkInfo = validatedApkInfo,
                filePath = filePath,
                ext = ext,
                assetName = assetName,
                downloadUrl = downloadUrl,
                sizeBytes = sizeBytes,
                releaseTag = releaseTag,
                isUpdate = isUpdate,
                onAfterInstallHandoff = { launchAttestationCheck(filePath) },
            )
        } else {
            installer.install(filePath, ext)
            launchAttestationCheck(filePath)
            if (platform != Platform.ANDROID) {
                sceneScope.launch {
                    _events.send(DetailsEvent.OnMessage(getString(Res.string.installer_saved_downloads)))
                }
            }
        }

        _state.value = _state.value.copy(downloadStage = DownloadStage.IDLE)
        currentAssetName = null
        appendLog(
            assetName = assetName,
            size = sizeBytes,
            tag = releaseTag,
            result = if (isUpdate) LogResult.Updated else LogResult.Installed,
        )
    }

    private suspend fun validateAndGateApk(
        filePath: String,
        payload: DetailsInstallPayload,
    ): ApkGateOutcome {
        val validationResult =
            installationManager.validateApk(
                filePath = filePath,
                isUpdate = payload.request.isUpdate,
                trackedPackageName = _state.value.installedApp?.packageName,
            )
        return when (validationResult) {
            is ApkValidationResult.ExtractionFailed -> {
                logger.warn(
                    "Could not extract APK info for ${payload.assetName}, " +
                        "proceeding with unvalidated install",
                )
                ApkGateOutcome.Proceed(null)
            }

            is ApkValidationResult.PackageMismatch -> {
                logger.error(
                    "Package name mismatch on update: " +
                        "APK=${validationResult.apkPackageName}, " +
                        "installed=${validationResult.installedPackageName}",
                )
                applyBlockedApkGateDecision(
                    gateDecision =
                        ApkInstallDecision.PackageMismatch(
                            expectedPackageName = validationResult.installedPackageName,
                            actualPackageName = validationResult.apkPackageName,
                        ),
                    apkInfo = null,
                    existingTarget = null,
                    filePath = filePath,
                    payload = payload,
                )
                ApkGateOutcome.Blocked
            }

            is ApkValidationResult.Valid -> {
                val allowed = evaluateDetailsApkGate(validationResult.apkInfo, filePath, payload)
                if (allowed) ApkGateOutcome.Proceed(validationResult.apkInfo) else ApkGateOutcome.Blocked
            }
        }
    }

    private fun launchAttestationCheck(filePath: String) {
        val repo = _state.value.repository ?: return
        val owner = repo.owner.login
        val repoName = repo.name

        _state.update { it.copy(attestationStatus = AttestationStatus.CHECKING) }

        sceneScope.launch {
            val result = attestationVerifier.verify(owner, repoName, filePath)
            _state.update {
                it.copy(
                    attestationStatus =
                        when (result) {
                            is VerificationResult.Verified -> AttestationStatus.VERIFIED
                            is VerificationResult.Unverified -> AttestationStatus.UNVERIFIED
                            is VerificationResult.Error -> AttestationStatus.UNABLE_TO_VERIFY
                        },
                )
            }
        }
    }

    private fun nowEpochMs(): Long = System.now().toEpochMilliseconds()

    private fun findReleaseForTag(releaseTag: String): GithubRelease? =
        _state.value.selectedRelease?.takeIf { it.tagName == releaseTag }
            ?: _state.value.allReleases.firstOrNull { it.tagName == releaseTag }

    private fun effectivePublishedAt(
        releaseTag: String,
        asset: GithubAsset?,
    ): String? =
        VersionMath.resolveEffectivePublishedAt(
            tagName = releaseTag,
            releasePublishedAt = findReleaseForTag(releaseTag)?.publishedAt,
            assetUpdatedAt = asset?.updatedAt,
            assetCreatedAt = asset?.createdAt,
        )

    private suspend fun evaluateDetailsApkGate(
        apkInfo: ApkPackageInfo,
        filePath: String,
        payload: DetailsInstallPayload,
    ): Boolean {
        val existingTarget = installedAppsRepository.getAppByPackage(apkInfo.packageName)
        val effectiveTarget =
            if (existingTarget != null && existingTarget.signingFingerprint == null) {
                val sysFp = packageMonitor.getInstalledPackageInfo(apkInfo.packageName)?.signingFingerprint
                existingTarget.copy(signingFingerprint = sysFp)
            } else {
                existingTarget
            }
        val gateDecision =
            ApkInstallGate.evaluate(
                expectedPackageName = if (payload.request.isUpdate) _state.value.installedApp?.packageName else null,
                existingTarget = effectiveTarget,
                apkInfo = apkInfo,
                allowDowngrade = payload.request.allowDowngrade,
                allowSignerOverride = false,
            )
        if (gateDecision == ApkInstallDecision.Proceed) return true
        applyBlockedApkGateDecision(gateDecision, apkInfo, existingTarget, filePath, payload)
        return false
    }

    private suspend fun applyBlockedApkGateDecision(
        gateDecision: ApkInstallDecision,
        apkInfo: ApkPackageInfo?,
        existingTarget: InstalledApp?,
        filePath: String,
        payload: DetailsInstallPayload,
    ) {
        when (gateDecision) {
            ApkInstallDecision.Proceed -> {
                return
            }

            is ApkInstallDecision.PackageMismatch -> {
                val message =
                    getString(
                        Res.string.update_package_mismatch,
                        gateDecision.actualPackageName,
                        gateDecision.expectedPackageName,
                    )
                _state.value = _state.value.copy(downloadStage = DownloadStage.IDLE, installError = message)
                currentAssetName = null
                appendLog(payload.assetName, payload.sizeBytes, payload.releaseTag, Error("Package name mismatch"))
                _events.send(DetailsEvent.OnMessage(message))
            }

            is ApkInstallDecision.SignerConflict -> {
                apkInfo?.let { info ->
                    _state.update { state ->
                        state.copy(
                            downloadStage = DownloadStage.IDLE,
                            signingKeyWarning =
                                SigningKeyWarning(
                                    packageName = info.packageName,
                                    expectedFingerprint = gateDecision.expectedFingerprint,
                                    actualFingerprint = gateDecision.actualFingerprint.orEmpty(),
                                    pendingDownloadUrl = payload.downloadUrl,
                                    pendingAssetName = payload.assetName,
                                    pendingSizeBytes = payload.sizeBytes,
                                    pendingReleaseTag = payload.releaseTag,
                                    pendingIsUpdate = payload.request.isUpdate,
                                    pendingFilePath = filePath,
                                    pendingApkInfo = info,
                                ),
                        )
                    }
                    appendLog(payload.assetName, payload.sizeBytes, payload.releaseTag, Error("Signing key changed"))
                }
            }

            is ApkInstallDecision.VersionCodeDowngrade -> {
                apkInfo?.let { info ->
                    _state.update { state ->
                        state.copy(
                            downloadStage = DownloadStage.IDLE,
                            downgradeWarning =
                                DowngradeWarning(
                                    packageName = info.packageName,
                                    currentVersion = existingTarget?.installedVersion ?: info.versionName,
                                    targetVersion = payload.releaseTag,
                                ),
                        )
                    }
                }
            }
        }
    }

    @Suppress("LongParameterList")
    private suspend fun executeAndroidInstallWithPreStaging(
        apkInfo: ApkPackageInfo,
        filePath: String,
        ext: String,
        assetName: String,
        downloadUrl: String,
        sizeBytes: Long,
        releaseTag: String,
        isUpdate: Boolean,
        onAfterInstallHandoff: () -> Unit = {},
    ) {
        val gatePkg = apkInfo.packageName
        val existingBeforeInstall = installedAppsRepository.getAppByPackage(gatePkg)
        val hadSameParkedFile =
            existingBeforeInstall?.isPendingInstall == true &&
                existingBeforeInstall.pendingInstallFilePath == filePath
        // Left in place, an earlier failure would hide the next one with the same reason.
        if (downloadOrchestrator.downloads.value[gatePkg]?.installFailureReason != null) {
            downloadOrchestrator.dismiss(gatePkg)
        }
        val handoffStartedAt = nowEpochMs()
        systemInstallSerializer.awaitFreeAndMarkPending(gatePkg, timeoutMs = 0L)
        saveInstalledAppToDatabase(
            apkInfo = apkInfo,
            assetName = assetName,
            assetUrl = downloadUrl,
            assetSize = sizeBytes,
            releaseTag = releaseTag,
            isUpdate = isUpdate,
            isPending = true,
            startedAt = handoffStartedAt,
            parkedFilePath = filePath,
        )
        val installOutcome =
            try {
                installer.install(filePath, ext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                systemInstallSerializer.markCompleted(gatePkg)
                rollbackStagedInstall(gatePkg, existingBeforeInstall, hadSameParkedFile)
                throw e
            }
        onAfterInstallHandoff()
        if (installOutcome == InstallOutcome.COMPLETED) {
            settleCompletedDetailsInstall(
                apkInfo = apkInfo,
                releaseTag = releaseTag,
                filePath = filePath,
                isFirstInstall = !existingBeforeInstall.isReallyInstalled(),
            )
        } else {
            handedOffPackage = gatePkg
            refreshInstalledAppSnapshot(gatePkg)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun syncCompletedOrchestratorInstall(
        entry: OrchestratedDownload,
        assetName: String,
        sizeBytes: Long,
        isUpdate: Boolean,
        isCompleted: Boolean,
    ) {
        try {
            val dbApp =
                _state.value.installedApp
                    ?.packageName
                    ?.let { installedAppsRepository.getAppByPackage(it) }
                    ?: _state.value.repository
                        ?.id
                        ?.let { installedAppsRepository.getAppsByRepoId(it).firstOrNull() }
            if (dbApp != null) {
                if (!isUpdate) {
                    applyPickedAssetVariantPreference(dbApp, assetName, entry.releaseTag)
                }
                if (!isUpdate && isCompleted && _state.value.isFavourite) {
                    favouritesRepository.updateFavoriteInstallStatus(
                        repoId = dbApp.repoId,
                        installed = true,
                        packageName = dbApp.packageName,
                    )
                }
                refreshInstalledAppSnapshot(dbApp.packageName)
            } else {
                fallbackPersistUntrackedOrchestratorApk(entry, assetName, sizeBytes, isUpdate, isCompleted)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.error("Failed to sync completed orchestrator install: ${t.message}")
        }
    }

    private suspend fun applyPickedAssetVariantPreference(
        dbApp: InstalledApp,
        assetName: String,
        releaseTag: String,
    ) {
        val installable = _state.value.installableAssets
        val pickedIndex = installable.indexOfFirst { it.name == assetName }.takeIf { it >= 0 }
        val siblingCount = installable.size.takeIf { it > 0 }
        val fingerprint =
            AssetVariant.fingerprintFromPickedAsset(
                pickedAssetName = assetName,
                siblingAssetCount = installable.size,
                releaseTag = releaseTag,
            )
        if (fingerprint != null || pickedIndex != null || siblingCount != null) {
            installedAppsRepository.setPreferredVariant(
                packageName = dbApp.packageName,
                variant = fingerprint?.variant ?: dbApp.preferredAssetVariant,
                tokens = fingerprint?.tokens?.let(AssetVariant::serializeTokens) ?: dbApp.preferredAssetTokens,
                glob = fingerprint?.glob ?: dbApp.assetGlobPattern,
                pickedIndex = pickedIndex ?: dbApp.pickedAssetIndex,
                siblingCount = siblingCount ?: dbApp.pickedAssetSiblingCount,
            )
        }
    }

    private suspend fun fallbackPersistUntrackedOrchestratorApk(
        entry: OrchestratedDownload,
        assetName: String,
        sizeBytes: Long,
        isUpdate: Boolean,
        isCompleted: Boolean,
    ) {
        val filePath = entry.filePath
        if (filePath != null && File(filePath).exists()) {
            val validation =
                installationManager.validateApk(
                    filePath = filePath,
                    isUpdate = isUpdate,
                    trackedPackageName = _state.value.installedApp?.packageName,
                )
            if (validation is ApkValidationResult.Valid) {
                saveInstalledAppToDatabase(
                    apkInfo = validation.apkInfo,
                    assetName = assetName,
                    assetUrl = entry.downloadUrl,
                    assetSize = sizeBytes,
                    releaseTag = entry.releaseTag,
                    isUpdate = isUpdate,
                    isPending = !isCompleted,
                    startedAt = nowEpochMs(),
                    parkedFilePath = filePath.takeIf { !isCompleted },
                    fallbackAssetDigest = entry.assetDigest,
                    downloadedFilePath = filePath,
                )
            } else {
                logger.warn("Orchestrator install settled but APK validation failed: $validation")
            }
        } else {
            logger.warn("Orchestrator install settled with no DB row and no local APK at $filePath")
        }
    }

    private suspend fun rollbackStagedInstall(
        packageName: String,
        existingBeforeInstall: InstalledApp?,
        hadSameParkedFile: Boolean,
    ) {
        try {
            when {
                existingBeforeInstall == null -> {
                    installedAppsRepository.deleteInstalledApp(packageName)
                }

                hadSameParkedFile -> {
                    installedAppsRepository.updateApp(existingBeforeInstall.copy(pendingInstallStartedAt = null))
                }

                else -> {
                    installedAppsRepository.updateApp(existingBeforeInstall)
                }
            }
            refreshInstalledAppSnapshot(packageName)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warn("Failed to roll back staged install for $packageName: ${t.message}")
        }
    }

    private suspend fun settleCompletedDetailsInstall(
        apkInfo: ApkPackageInfo,
        releaseTag: String,
        filePath: String,
        isFirstInstall: Boolean,
    ) {
        systemInstallSerializer.markCompleted(apkInfo.packageName)
        val sysInfo =
            try {
                packageMonitor.getInstalledPackageInfo(apkInfo.packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        val settledCode = apkInfo.versionCode.takeIf { it > 0L } ?: sysInfo?.versionCode ?: 0L
        val settledName = apkInfo.versionName.takeIf { it.isNotBlank() } ?: sysInfo?.versionName ?: releaseTag
        val settledAt = sysInfo?.lastUpdateTime ?: nowEpochMs()
        installedAppsRepository.settlePendingInstall(
            packageName = apkInfo.packageName,
            reached =
                PendingInstallResolution.Reached(
                    resolvedTag = releaseTag,
                    versionName = settledName,
                    versionCode = settledCode,
                    installedAt = settledAt,
                ),
            at = settledAt,
        )
        val repo = _state.value.repository
        if (isFirstInstall && _state.value.isFavourite && repo != null) {
            favouritesRepository.updateFavoriteInstallStatus(
                repoId = repo.id,
                installed = true,
                packageName = apkInfo.packageName,
            )
        }
        try {
            installedAppsRepository.discardParkedInstall(apkInfo.packageName, filePath)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warn("Failed to discard parked install file after completion: ${t.message}")
        }
        downloadOrchestrator.dismiss(currentDownloadKey())
        downloadOrchestrator.dismiss(apkInfo.packageName)
        refreshInstalledAppSnapshot(apkInfo.packageName)
    }

    private suspend fun refreshInstalledAppSnapshot(packageName: String) {
        val refreshed = installedAppsRepository.getAppByPackage(packageName)
        _state.update { it.copy(installedApp = refreshed) }
    }

    @Suppress("LongParameterList")
    private suspend fun saveInstalledAppToDatabase(
        apkInfo: ApkPackageInfo,
        assetName: String,
        assetUrl: String,
        assetSize: Long,
        releaseTag: String,
        isUpdate: Boolean,
        isPending: Boolean,
        startedAt: Long,
        parkedFilePath: String? = null,
        fallbackAssetDigest: String? = null,
        downloadedFilePath: String? = parkedFilePath,
    ) {
        val repo = _state.value.repository ?: return
        val pendingPath = parkedFilePath?.takeIf { isPending }
        val sourceRelease =
            _state.value.selectedRelease?.takeIf { it.tagName == releaseTag }
                ?: _state.value.allReleases.firstOrNull { it.tagName == releaseTag }
        val sourceAsset = sourceRelease?.assets?.firstOrNull { it.name == assetName }
        val identityKnown = sourceRelease != null && sourceAsset != null
        val releaseId = sourceRelease?.id.takeIf { identityKnown }
        val assetId = sourceAsset?.id.takeIf { identityKnown }
        val resolvedDigest = sourceAsset?.digest.takeIf { identityKnown } ?: fallbackAssetDigest
        val effectiveReleasePublishedAt = effectivePublishedAt(releaseTag, sourceAsset)

        if (isUpdate) {
            installationManager.updateInstalledAppVersion(
                UpdateInstalledAppParams(
                    apkInfo = apkInfo,
                    assetName = assetName,
                    assetUrl = assetUrl,
                    releaseTag = releaseTag,
                    releaseId = releaseId,
                    assetId = assetId,
                    assetDigest = resolvedDigest,
                    releasePublishedAt = effectiveReleasePublishedAt,
                    isPendingInstall = isPending,
                    pendingInstallFilePath = pendingPath,
                    startedAt = startedAt,
                    downloadedFilePath = downloadedFilePath,
                ),
            )
            return
        }
        persistNewInstalledApp(
            repo = repo,
            apkInfo = apkInfo,
            assetName = assetName,
            assetUrl = assetUrl,
            assetSize = assetSize,
            releaseTag = releaseTag,
            releaseId = releaseId,
            assetId = assetId,
            resolvedDigest = resolvedDigest,
            releasePublishedAt = effectiveReleasePublishedAt,
            isPending = isPending,
            pendingPath = pendingPath,
            startedAt = startedAt,
            downloadedFilePath = downloadedFilePath,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun persistNewInstalledApp(
        repo: GithubRepoSummary,
        apkInfo: ApkPackageInfo,
        assetName: String,
        assetUrl: String,
        assetSize: Long,
        releaseTag: String,
        releaseId: Long?,
        assetId: Long?,
        resolvedDigest: String?,
        releasePublishedAt: String?,
        isPending: Boolean,
        pendingPath: String?,
        startedAt: Long,
        downloadedFilePath: String?,
    ) {
        val installable = _state.value.installableAssets
        val reloaded =
            installationManager.saveNewInstalledApp(
                SaveInstalledAppParams(
                    repo = repo,
                    apkInfo = apkInfo,
                    assetName = assetName,
                    assetUrl = assetUrl,
                    assetSize = assetSize,
                    releaseTag = releaseTag,
                    releaseId = releaseId,
                    assetId = assetId,
                    assetDigest = resolvedDigest,
                    releasePublishedAt = releasePublishedAt,
                    isPendingInstall = isPending,
                    isFavourite = _state.value.isFavourite,
                    siblingAssetCount = installable.size,
                    pickedAssetIndex = installable.indexOfFirst { it.name == assetName }.takeIf { it >= 0 },
                    pendingInstallFilePath = pendingPath,
                    startedAt = startedAt,
                    sourceHost = sourceHostParam,
                    downloadedFilePath = downloadedFilePath,
                ),
            )
        _state.value = _state.value.copy(installedApp = reloaded)
        if (!isPending) {
            downloadOrchestrator.dismiss("${repo.owner.login}/${repo.name}")
            downloadOrchestrator.dismiss(apkInfo.packageName)
        }
    }

    private fun downloadAsset(
        downloadUrl: String,
        assetName: String,
        sizeBytes: Long,
        releaseTag: String,
    ) {
        currentDownloadJob?.cancel()
        val packageKey = orchestratorKey()
        val repository = _state.value.repository ?: return

        val asset =
            _state.value.selectedRelease
                ?.assets
                ?.find { it.downloadUrl == downloadUrl }
                ?: _state.value.primaryAsset
                ?: return
        currentAssetName = assetName

        appendLog(
            assetName = assetName,
            size = sizeBytes,
            tag = releaseTag,
            result = LogResult.DownloadStarted,
        )
        _state.value =
            _state.value.copy(
                downloadStage = DownloadStage.DOWNLOADING,
                downloadError = null,
                installError = null,
                downloadProgressPercent = null,
            )

        startedDownloadKey.value = packageKey
        currentDownloadJob =
            sceneScope.launch {
                try {
                    downloadOrchestrator.enqueue(
                        DownloadSpec(
                            packageName = packageKey,
                            repoOwner = repository.owner.login,
                            repoName = repository.name,
                            repoId = repository.id,
                            sourceHost = sourceHostParam,
                            repoOwnerAvatarUrl = repository.owner.avatarUrl,
                            repoDescription = repository.description,
                            asset = asset,
                            displayAppName = repository.name,
                            installPolicy = InstallPolicy.DeferUntilUserAction,
                            releaseTag = releaseTag,
                            releaseId = findReleaseForTag(releaseTag)?.id,
                            releasePublishedAt = effectivePublishedAt(releaseTag, asset),
                            enforceTargetPackage = false,
                            allowDowngrade = false,
                            pickedAssetIndex = pickedAssetIndexOf(asset),
                            siblingAssetCount = _state.value.installableAssets.size,
                        ),
                    )
                    observeOrchestratorEntry(
                        packageKey = packageKey,
                        payload =
                            DetailsInstallPayload(
                                downloadUrl = downloadUrl,
                                assetName = assetName,
                                sizeBytes = sizeBytes,
                                releaseTag = releaseTag,
                                request = DetailsInstallRequest(isUpdate = false),
                            ),
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    _state.value =
                        _state.value.copy(
                            downloadStage = DownloadStage.IDLE,
                            downloadError = t.message,
                        )
                    currentAssetName = null
                    appendLog(
                        assetName = assetName,
                        size = sizeBytes,
                        tag = releaseTag,
                        result = Error(t.message),
                    )
                }
            }
    }

    private fun appendLog(
        assetName: String,
        size: Long,
        tag: String,
        result: LogResult,
    ) {
        val now =
            System
                .now()
                .toLocalDateTime(TimeZoneContext.System.currentTimeZone())
                .format(
                    LocalDateTime.Format {
                        year()
                        char('-')
                        monthNumber()
                        char('-')
                        day()
                        char(' ')
                        hour()
                        char(':')
                        minute()
                        char(':')
                        second()
                    },
                )
        val newItem =
            InstallLogItem(
                timeIso = now,
                assetName = assetName,
                assetSizeBytes = size,
                releaseTag = tag,
                result = result,
            )
        _state.value =
            _state.value.copy(
                installLogs = listOf(newItem) + _state.value.installLogs,
            )
    }

    override fun onCleared() {
        super.onCleared()

        releaseWindowGate.advancePageGeneration()
        cancelAllReadJobs()
        observeInstalledAppJob?.cancel()
        observeInstalledAppJob = null
        currentDownloadJob?.cancel()

        // The same app can be open in another tab, so only a download that this page started is handed over.
        val packageKey = startedDownloadKey.value ?: return
        appScope.launch {
            try {
                downloadOrchestrator.downgradeToDeferred(packageKey)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.error("Failed to downgrade orchestrator on screen leave: ${t.message}")
            }
        }
    }

    private data class ReleasesRead(
        val releases: List<GithubRelease> = emptyList(),
        val failed: Boolean = false,
        val fromCache: Boolean = false,
    )

    private sealed interface ReadmeRead {
        val markdown: String? get() = null
        val language: String? get() = null

        data object Empty : ReadmeRead

        data object Failed : ReadmeRead

        data class Loaded(
            override val markdown: String,
            override val language: String?,
        ) : ReadmeRead
    }

    private data class ResolvedReleaseSections(
        val installedApp: InstalledApp?,
        val selectedRelease: GithubRelease?,
        val selectedReleaseCategory: ReleaseCategory,
        val deviceBuildReleaseIds: ImmutableSet<Long>,
        val installableAssets: List<GithubAsset>,
        val primaryAsset: GithubAsset?,
        val insights: ReleaseInsights,
    )

    @Suppress("TooGenericExceptionCaught")
    private suspend fun shouldAutoLoadSections(): Boolean {
        autoLoadSections?.let { return it }
        val enabled =
            try {
                tweaksRepository.getDetailAutoLoadSections().first()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                true
            }
        autoLoadSections = enabled
        return enabled
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun fetchRepositorySummary(): GithubRepoSummary =
        when {
            sourceHostParam != null -> {
                if (ownerParam.isBlank() || repoParam.isBlank()) {
                    error("Foreign-source Details opened without owner/repo for host=$sourceHostParam")
                }
                detailsRepository.getRepositoryByOwnerAndName(
                    owner = ownerParam,
                    name = repoParam,
                    sourceHost = sourceHostParam,
                )
            }

            ownerParam.isNotEmpty() && repoParam.isNotEmpty() -> {
                detailsRepository.getRepositoryByOwnerAndName(
                    owner = ownerParam,
                    name = repoParam,
                    sourceHost = null,
                )
            }

            else -> {
                detailsRepository.getRepositoryById(repositoryId)
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun readReleases(repo: GithubRepoSummary): ReleasesRead {
        val owner = repo.owner.login
        val name = repo.name
        val cachedReleases =
            detailsRepository.getCachedReleases(
                owner = owner,
                repo = name,
                sourceHost = sourceHostParam,
            )
        if (cachedReleases != null) {
            return ReleasesRead(releases = cachedReleases.releases, failed = false, fromCache = true)
        }
        return try {
            ReleasesRead(
                releases =
                    detailsRepository.getAllReleases(
                        owner = owner,
                        repo = name,
                        defaultBranch = repo.defaultBranch,
                        sourceHost = sourceHostParam,
                    ),
                failed = false,
                fromCache = false,
            )
        } catch (_: RateLimitException) {
            rateLimited.set(true)
            ReleasesRead(releases = emptyList(), failed = true, fromCache = false)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warn("Failed to load releases: ${t.message}")
            ReleasesRead(releases = emptyList(), failed = true, fromCache = false)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun readReadme(repo: GithubRepoSummary): ReadmeRead =
        try {
            val result =
                detailsRepository.getReadme(
                    owner = repo.owner.login,
                    repo = repo.name,
                    defaultBranch = repo.defaultBranch,
                    sourceHost = sourceHostParam,
                )
            if (result != null) ReadmeRead.Loaded(result.first, result.second) else ReadmeRead.Empty
        } catch (_: RateLimitException) {
            rateLimited.set(true)
            ReadmeRead.Failed
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warn("Failed to load readme: ${t.message}")
            ReadmeRead.Failed
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun readInstalledAppsForRepo(repoId: Long): List<InstalledApp> =
        try {
            val dbApps = installedAppsRepository.getAppsByRepoId(repoId)
            dbApps.map { dbApp ->
                if (!dbApp.isPendingInstall) {
                    dbApp
                } else {
                    val systemInfo = packageMonitor.getInstalledPackageInfo(dbApp.packageName)
                    val resolution = dbApp.pendingInstallResolution(systemInfo)
                    if (resolution is PendingInstallResolution.Reached) {
                        installedAppsRepository.settlePendingInstall(
                            packageName = dbApp.packageName,
                            reached = resolution,
                            at = systemInfo?.lastUpdateTime ?: nowEpochMs(),
                        )
                        installedAppsRepository.discardParkedInstall(
                            dbApp.packageName,
                            dbApp.pendingInstallFilePath,
                        )
                        installedAppsRepository.getAppByPackage(dbApp.packageName) ?: dbApp
                    } else {
                        dbApp
                    }
                }
            }
        } catch (_: RateLimitException) {
            rateLimited.set(true)
            emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.error("Failed to load installed apps: ${t.message}")
            emptyList()
        }

    private fun resolveReleaseSections(
        allReleases: List<GithubRelease>,
        allInstalledApps: List<InstalledApp>,
        installedApp: InstalledApp?,
    ): ResolvedReleaseSections {
        val userPick = allReleases.userPick()
        if (userPick != null) return resolvePickedReleaseSections(userPick, allReleases, allInstalledApps, installedApp)
        val installedAssetName =
            installedApp?.let {
                it.installedAssetName ?: it.latestAssetName ?: it.pendingInstallAssetName
            }
        val installedVersionTag = installedApp?.installedVersion
        val installedRelease =
            allReleases.firstOrNull {
                VersionMath.isExactSameVersion(it.tagName, installedVersionTag)
            } ?: allReleases.firstOrNull {
                VersionMath.isSameVersion(it.tagName, installedVersionTag)
            }
        val installedChannel =
            if (installedRelease?.isEffectivelyPreRelease() == true) {
                ReleaseCategory.PRE_RELEASE
            } else {
                ReleaseCategory.STABLE
            }
        val deviceBuildIds = deviceBuildReleaseIds(allReleases)
        val selectedRelease =
            allReleases.updateTargetOf(installedApp)
                ?: installedApp?.let { app ->
                    allReleases.firstOwnedBy(
                        app = app,
                        category = installedChannel,
                        repoApps = allInstalledApps,
                        anchorAssetName = installedAssetName,
                    )
                }
                ?: allReleases.filter { it.id in deviceBuildIds }.firstInCategory(installedChannel)
                ?: allReleases.firstInCategory(installedChannel)
                ?: allReleases.firstInCategory(ReleaseCategory.ALL)
        val resolvedCategory =
            if (selectedRelease?.isEffectivelyPreRelease() == true) {
                ReleaseCategory.PRE_RELEASE
            } else {
                ReleaseCategory.STABLE
            }
        val (installable, primary) =
            recomputeAssetsForRelease(selectedRelease, installedApp, installedAssetName)
        val insights = computeReleaseInsights(allReleases, installedApp)
        return ResolvedReleaseSections(
            installedApp = installedApp,
            selectedRelease = selectedRelease,
            selectedReleaseCategory = resolvedCategory,
            deviceBuildReleaseIds = deviceBuildIds,
            installableAssets = installable,
            primaryAsset = primary,
            insights = insights,
        )
    }

    private fun List<GithubRelease>.userPick(): GithubRelease? =
        _state.value.selectedRelease?.takeIf { hasUserPickedRelease }?.let { picked ->
            firstOrNull { it.id == picked.id } ?: firstOrNull { it.tagName == picked.tagName }
        }

    private fun resolvePickedReleaseSections(
        picked: GithubRelease,
        allReleases: List<GithubRelease>,
        allInstalledApps: List<InstalledApp>,
        installedApp: InstalledApp?,
    ): ResolvedReleaseSections {
        val (installable, recommended) = recomputeAssetsForRelease(picked, installedApp)
        val primary = picked.assets.firstOrNull { it.name == pickedAssetName } ?: recommended
        val owner =
            pickPrimaryInstalledApp(allInstalledApps, primary?.name, installable, allReleases, picked.tagName)
        return ResolvedReleaseSections(
            installedApp = owner,
            selectedRelease = picked,
            selectedReleaseCategory = _state.value.selectedReleaseCategory,
            deviceBuildReleaseIds = deviceBuildReleaseIds(allReleases),
            installableAssets = installable,
            primaryAsset = primary,
            insights = computeReleaseInsights(allReleases, owner),
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private fun launchLatestReleasePreview(
        repo: GithubRepoSummary,
        installedApps: Deferred<List<InstalledApp>>,
        pageGen: Long,
        windowToken: Long,
    ) {
        latestPreviewJob?.cancel()
        latestPreviewJob =
            sceneScope.launch {
                val preview =
                    try {
                        detailsRepository.getLatestPublishedRelease(
                            owner = repo.owner.login,
                            repo = repo.name,
                            defaultBranch = repo.defaultBranch,
                            sourceHost = sourceHostParam,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: GatewayAccessDeniedException) {
                        if (releaseWindowGate.isWindowCurrent(pageGen, windowToken)) {
                            _state.update { it.copy(accessNotice = e.notice) }
                        }
                        logger.warn("Latest release preview blocked by gateway: ${e.failureCode.wireName}")
                        null
                    } catch (t: Throwable) {
                        logger.debug("Latest release preview skipped for ${repo.name}: ${t.message}")
                        null
                    } ?: return@launch
                val allInstalledApps = installedApps.await()
                if (!releaseWindowGate.isWindowCurrent(pageGen, windowToken)) return@launch
                applyLatestReleasePreview(repo.id, preview, allInstalledApps)
            }
    }

    // The preview can be installed, so it needs the installed app that the install checks compare with.
    private fun applyLatestReleasePreview(
        repoId: Long,
        preview: GithubRelease,
        allInstalledApps: List<InstalledApp>,
    ) {
        val current = _state.value
        if (current.repository?.id != repoId || current.allReleases.isNotEmpty() || hasUserPickedRelease) return
        val previewList = listOf(preview)
        val installedApp = resolveInitialInstalledApp(allInstalledApps)
        val sections = resolveReleaseSections(previewList, allInstalledApps, installedApp)
        // The newest release can hold another app of the repo; then only the full list shows the right one.
        if (installedApp != null && !sections.belongsTo(installedApp, allInstalledApps)) return
        _state.update { state ->
            if (state.repository?.id != repoId || state.allReleases.isNotEmpty() || hasUserPickedRelease) {
                state
            } else {
                state.copy(
                    selectedRelease = preview,
                    selectedReleaseCategory = sections.selectedReleaseCategory,
                    releasePlatforms = platformsByRelease(previewList),
                    deviceBuildReleaseIds = sections.deviceBuildReleaseIds,
                    installableAssets = sections.installableAssets,
                    primaryAsset = sections.primaryAsset,
                    installedApp = installedApp,
                    installedApps = allInstalledApps,
                )
            }
        }
    }

    private fun ResolvedReleaseSections.belongsTo(
        app: InstalledApp,
        repoApps: List<InstalledApp>,
    ): Boolean {
        val fileName = primaryAsset?.name ?: return true
        val owner =
            pickPrimaryInstalledApp(
                repoApps,
                fileName,
                installableAssets,
                listOfNotNull(selectedRelease),
                selectedRelease?.tagName,
            )
        return owner?.packageName == app.packageName
    }

    @Suppress("TooGenericExceptionCaught")
    private fun launchBackgroundInstalledAppSync() {
        installedAppSyncJob?.cancel()
        installedAppSyncJob =
            sceneScope.launch {
                try {
                    val syncResult = syncInstalledAppsUseCase()
                    if (syncResult.isFailure) {
                        logger.warn("Sync had issues but continuing: ${syncResult.exceptionOrNull()?.message}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.warn("Background installed-app sync failed: ${t.message}")
                }
            }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun readIsFavourite(repoId: Long): Boolean? =
        try {
            favouritesRepository.isFavoriteSync(repoId)
        } catch (_: RateLimitException) {
            rateLimited.set(true)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.error("Failed to load if repo is favourite: ${t.localizedMessage}")
            false
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun readIsStarred(repoId: Long): Boolean? =
        try {
            starredRepository.isStarred(repoId)
        } catch (_: RateLimitException) {
            rateLimited.set(true)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.error("Failed to load if repo is starred: ${t.localizedMessage}")
            false
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun readStats(
        owner: String,
        name: String,
    ): zed.rainxch.details.domain.model.RepoStats? =
        try {
            detailsRepository.getRepoStats(owner = owner, repo = name, sourceHost = sourceHostParam)
        } catch (_: RateLimitException) {
            rateLimited.set(true)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun readUserProfile(owner: String): zed.rainxch.core.domain.model.account.github.GithubUserProfile? {
        if (sourceHostParam != null) return null
        return try {
            detailsRepository.getUserProfile(owner)
        } catch (_: RateLimitException) {
            rateLimited.set(true)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warn("Failed to load user profile: ${t.message}")
            null
        }
    }

    private suspend fun formatRateLimitMessage(e: RateLimitException): String {
        val seconds = e.rateLimitInfo.timeUntilReset().inWholeSeconds
        val signedIn = userSessionRepository.isCurrentlyUserLoggedIn()
        val base =
            if (seconds > 0L) {
                getString(Res.string.rate_limit_exceeded_retry_in, seconds.toInt())
            } else {
                getString(Res.string.rate_limit_exceeded)
            }
        return if (!signedIn) {
            base + " " + getString(Res.string.rate_limit_exceeded_signin_hint)
        } else {
            base
        }
    }

    private fun resolveInitialInstalledApp(allInstalledApps: List<InstalledApp>): InstalledApp? =
        packageNameParam
            ?.takeIf { it.isNotBlank() }
            ?.let { pkg -> allInstalledApps.firstOrNull { it.packageName == pkg } }
            ?: pickPrimaryInstalledApp(allInstalledApps, null, emptyList())

    private fun publishInitialReleaseSnapshot(
        repo: GithubRepoSummary,
        autoLoad: Boolean,
        releasesRead: ReleasesRead,
        allInstalledApps: List<InstalledApp>,
        sections: ResolvedReleaseSections,
    ) {
        val isAndroid = platform == Platform.ANDROID
        _state.update {
            val nextSectionsLoad =
                if (autoLoad) {
                    SectionsLoad().finish(
                        releasesFailed = releasesRead.failed,
                        readmeFailed = it.sectionsLoad.readmeFailed,
                    )
                } else {
                    SectionsLoad()
                }
            it.copy(
                isLoading = false,
                areSectionsPending = false,
                errorMessage = null,
                repository = repo,
                allReleases = releasesRead.releases,
                releasePlatforms =
                    platformsByRelease(releasesRead.releases.ifEmpty { listOfNotNull(sections.selectedRelease) }),
                deviceBuildReleaseIds = sections.deviceBuildReleaseIds,
                releaseLines = releaseLines(releasesRead.releases),
                releasesLoadFailed = releasesRead.failed,
                isRetryingReleases = false,
                selectedRelease = sections.selectedRelease,
                selectedReleaseCategory = sections.selectedReleaseCategory,
                installableAssets = sections.installableAssets,
                primaryAsset = sections.primaryAsset,
                sectionsLoad = nextSectionsLoad,
                systemArchitecture = installer.detectSystemArchitecture(),
                isObtainiumAvailable = installer.isObtainiumInstalled(),
                isObtainiumEnabled = isAndroid,
                isAppManagerAvailable = installer.isAppManagerInstalled(),
                isAppManagerEnabled = isAndroid,
                installedApp = sections.installedApp,
                installedApps = allInstalledApps,
                deviceLanguageCode = translationRepository.getDeviceLanguageCode(),
                isComingFromUpdate = isComingFromUpdate,
                stalledStableSinceDays = sections.insights.stalledStableSinceDays,
                mergedChangelog = sections.insights.mergedChangelog,
                mergedChangelogBaseTag = sections.insights.mergedChangelogBaseTag,
                latestStableHasInstallableAsset = sections.insights.latestStableHasInstallableAsset,
            )
        }
    }

    private suspend fun executeInitialLoad(lease: ReleaseWindowLease) {
        rateLimited.set(false)
        val autoLoad = shouldAutoLoadSections()
        if (!releaseWindowGate.isActive(lease)) return
        _state.update {
            it.copy(
                isLoading = true,
                areSectionsPending = autoLoad,
                isRefreshing = false,
                errorMessage = null,
                accessNotice = null,
                sectionsLoad = if (autoLoad) SectionsLoad().begin() else SectionsLoad(),
            )
        }

        val repo = fetchRepositorySummary()
        if (!releaseWindowGate.isActive(lease)) return
        sceneScope.launch { seenReposRepository.markAsSeen(repo) }
        launchBackgroundInstalledAppSync()

        // Paint header immediately once repository metadata arrives; slow sections fill in behind it.
        _state.update {
            it.copy(
                repository = repo,
                isLoading = true,
                areSectionsPending = autoLoad,
                errorMessage = null,
                accessNotice = null,
            )
        }

        loadSectionsAfterHeader(repo = repo, autoLoad = autoLoad, lease = lease)
    }

    private suspend fun loadSectionsAfterHeader(
        repo: GithubRepoSummary,
        autoLoad: Boolean,
        lease: ReleaseWindowLease,
    ) {
        val owner = repo.owner.login
        val name = repo.name
        val pageGen = lease.pageGeneration
        val readmeToken = releaseWindowGate.nextReadmeToken()
        launchSecondaryFieldCollectors(
            repo = repo,
            autoLoad = autoLoad,
            pageGen = pageGen,
            readmeToken = readmeToken,
        )

        kotlinx.coroutines.coroutineScope {
            val installedAppsDeferred = async { readInstalledAppsForRepo(repo.id) }
            val cachedReleases =
                if (autoLoad) {
                    detailsRepository.getCachedReleases(owner = owner, repo = name, sourceHost = sourceHostParam)
                } else {
                    null
                }
            if (autoLoad && cachedReleases == null) {
                launchLatestReleasePreview(
                    repo = repo,
                    installedApps = installedAppsDeferred,
                    pageGen = pageGen,
                    windowToken = lease.windowToken,
                )
            }

            val allReleasesDeferred = async { readFirstReleases(repo, autoLoad, cachedReleases) }

            val allInstalledApps = installedAppsDeferred.await()
            val releasesRead = allReleasesDeferred.await()
            checkForWindowsZip(repo, releasesRead.releases)
            if (!releaseWindowGate.isActive(lease)) return@coroutineScope
            if (!releasesRead.failed) latestPreviewJob?.cancel()
            val installedApp = resolveInitialInstalledApp(allInstalledApps)
            // Without the list the previewed release stays on the page, so it can still be installed.
            val knownReleases =
                if (releasesRead.failed) listOfNotNull(_state.value.selectedRelease) else releasesRead.releases
            val sections = resolveReleaseSections(knownReleases, allInstalledApps, installedApp)

            logger.debug("Loaded repo: ${repo.name}, installedApp: ${sections.installedApp?.packageName}")
            initialLoadCompleted = true
            releaseWindowGate.release(lease)
            publishInitialReleaseSnapshot(repo, autoLoad, releasesRead, allInstalledApps, sections)

            if (releasesRead.fromCache) {
                revalidateReleases(expectedPageGen = pageGen, expectedWindowToken = lease.windowToken)
            }
            observeInstalledApp(repo.id)
            if (autoLoad && !sections.selectedRelease?.description.isNullOrBlank()) {
                maybeAutoTranslate(readmeBody = null, releaseDescription = sections.selectedRelease.description)
            }
        }
    }

    private suspend fun readFirstReleases(
        repo: GithubRepoSummary,
        autoLoad: Boolean,
        cachedReleases: CachedReleases?,
    ): ReleasesRead =
        when {
            !autoLoad -> ReleasesRead()
            cachedReleases != null -> ReleasesRead(releases = cachedReleases.releases, fromCache = true)
            else -> readReleases(repo)
        }

    private fun launchSecondaryFieldCollectors(
        repo: GithubRepoSummary,
        autoLoad: Boolean,
        pageGen: Long,
        readmeToken: Long,
    ) {
        secondaryFieldsJob?.cancel()
        secondaryFieldsJob =
            sceneScope.launch {
                val owner = repo.owner.login
                val name = repo.name
                launch {
                    val isFavorite = readIsFavourite(repo.id)
                    if (!releaseWindowGate.isPageCurrent(pageGen)) return@launch
                    _state.update {
                        it.copy(isFavourite = if (favouriteTouched) it.isFavourite else isFavorite ?: it.isFavourite)
                    }
                }
                launch {
                    val isStarred = readIsStarred(repo.id)
                    if (!releaseWindowGate.isPageCurrent(pageGen)) return@launch
                    _state.update {
                        it.copy(isStarred = if (starredTouched) it.isStarred else isStarred ?: it.isStarred)
                    }
                    if (repo.supportsGitHubStars && isStarred != true && !starredTouched) {
                        starCheckJob = launch { checkStarOnGitHub(repo, pageGen) }
                    }
                }
                launch {
                    val stats = readStats(owner, name)
                    if (!releaseWindowGate.isPageCurrent(pageGen)) return@launch
                    _state.update { it.copy(stats = stats) }
                }
                launch {
                    val userProfile = readUserProfile(owner)
                    if (!releaseWindowGate.isPageCurrent(pageGen)) return@launch
                    _state.update { it.copy(userProfile = userProfile) }
                }
                launch {
                    loadReviewsPreview(repo)
                }
                if (autoLoad) {
                    launch {
                        val readme = readReadme(repo)
                        if (!releaseWindowGate.isReadmeCurrent(pageGen, readmeToken)) return@launch
                        applyInitialReadme(readme)
                    }
                }
            }
    }

    // The local table only knows the last sync, so a star added elsewhere can be missing.
    private suspend fun checkStarOnGitHub(
        repo: GithubRepoSummary,
        pageGen: Long,
    ) {
        val starredOnGitHub =
            userSessionRepository.isCurrentlyUserLoggedIn() &&
                starredRepository.verifyStarred(repo.owner.login, repo.name) == true
        if (!starredOnGitHub || !releaseWindowGate.isPageCurrent(pageGen)) return
        _state.update { if (starredTouched) it else it.copy(isStarred = true) }
    }

    private fun applyInitialReadme(readme: ReadmeRead) {
        _state.update { current ->
            current.copy(
                readmeMarkdown = readme.markdown ?: current.readmeMarkdown,
                readmeLanguage = readme.language ?: current.readmeLanguage,
                sectionsLoad = current.sectionsLoad.copy(readmeFailed = readme is ReadmeRead.Failed),
            )
        }
        if (readme is ReadmeRead.Loaded) {
            maybeAutoTranslate(
                readmeBody = readme.markdown,
                releaseDescription = _state.value.selectedRelease?.description,
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun loadInitial(isRetry: Boolean = false) {
        releaseWindowGate.advancePageGeneration()
        cancelAllReadJobs()
        favouriteTouched = false
        starredTouched = false
        initialLoadCompleted = false
        unfinishedReads = emptySet()
        retryAfterSignIn = false
        val lease = releaseWindowGate.tryAcquire(ReleaseWindowOwner.Initial) ?: return
        val job =
            sceneScope.launch(userRetryIf(isRetry)) {
                try {
                    executeInitialLoad(lease)
                } catch (e: GatewayAccessDeniedException) {
                    if (!releaseWindowGate.isActive(lease)) return@launch
                    logger.warn("Details blocked by gateway: ${e.failureCode.wireName}")
                    _state.update {
                        it.copy(
                            isLoading = false,
                            areSectionsPending = false,
                            errorMessage = null,
                            accessNotice = e.notice,
                        )
                    }
                } catch (e: RateLimitException) {
                    if (!releaseWindowGate.isActive(lease)) return@launch
                    logger.error("Rate limited: ${e.message}")
                    val message = formatRateLimitMessage(e)
                    _state.update {
                        it.copy(
                            isLoading = false,
                            areSectionsPending = false,
                            errorMessage = message,
                            errorKind = ErrorKind.RATE_LIMIT,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    if (!releaseWindowGate.isActive(lease)) return@launch
                    logger.error("Details load failed: ${t.message}")
                    _state.update {
                        it.copy(
                            isLoading = false,
                            areSectionsPending = false,
                            errorMessage = getString(Res.string.failed_to_load_details),
                            errorKind = t.toErrorKind(),
                        )
                    }
                }
            }
        initialLoadJob = job
        job.invokeOnCompletion { releaseWindowGate.release(lease) }
    }

    private fun loadDeferredSections(isRetry: Boolean = false) {
        val repo = _state.value.repository ?: return
        val lease =
            if (_state.value.sectionsLoad.canStart) {
                releaseWindowGate.tryAcquire(ReleaseWindowOwner.Deferred)
            } else {
                null
            } ?: return
        revalidateReleasesJob?.cancel()
        deferredSectionsJob?.cancel()
        val readmeToken = releaseWindowGate.nextReadmeToken()
        _state.update {
            it.copy(
                areSectionsPending = true,
                sectionsLoad = it.sectionsLoad.begin(isRequested = true),
            )
        }
        val job =
            sceneScope.launch(userRetryIf(isRetry)) {
                executeDeferredSectionsLoad(repo = repo, lease = lease, readmeToken = readmeToken)
            }
        deferredSectionsJob = job
        job.invokeOnCompletion { onDeferredSectionsComplete(lease) }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun executeDeferredSectionsLoad(
        repo: GithubRepoSummary,
        lease: ReleaseWindowLease,
        readmeToken: Long,
    ) {
        try {
            rateLimited.set(false)
            kotlinx.coroutines.coroutineScope {
                val releasesDeferred = async { readReleases(repo) }
                val readmeDeferred = async { readReadme(repo) }
                val releasesRead = releasesDeferred.await()
                val readme = readmeDeferred.await()
                checkForWindowsZip(repo, releasesRead.releases)
                if (!releaseWindowGate.isActive(lease) ||
                    !releaseWindowGate.isReadmeCurrent(lease.pageGeneration, readmeToken)
                ) {
                    return@coroutineScope
                }
                publishDeferredSectionsResult(lease, releasesRead, readme)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            if (!releaseWindowGate.isActive(lease)) return
            releaseWindowGate.release(lease)
            logger.warn("Deferred sections load failed: ${t.message}")
            _state.update {
                it.copy(
                    areSectionsPending = false,
                    releasesLoadFailed = true,
                    sectionsLoad = it.sectionsLoad.copy(phase = SectionsLoadPhase.Failed),
                )
            }
        } finally {
            releaseWindowGate.release(lease)
        }
    }

    private fun publishDeferredSectionsResult(
        lease: ReleaseWindowLease,
        releasesRead: ReleasesRead,
        readme: ReadmeRead,
    ) {
        val sections =
            if (releasesRead.failed) {
                null
            } else {
                resolveReleaseSections(
                    allReleases = releasesRead.releases,
                    allInstalledApps = _state.value.installedApps,
                    installedApp = _state.value.installedApp,
                )
            }
        val finishedLoad =
            SectionsLoad().finish(
                releasesFailed = releasesRead.failed,
                readmeFailed = readme is ReadmeRead.Failed,
            )
        releaseWindowGate.release(lease)
        _state.update { current ->
            current.withDeferredSections(releasesRead, sections, readme, finishedLoad)
        }
        if (releasesRead.fromCache) {
            revalidateReleases(
                expectedPageGen = lease.pageGeneration,
                expectedWindowToken = lease.windowToken,
            )
        }
        if (sections != null) {
            maybeAutoTranslate(
                readmeBody = readme.markdown,
                releaseDescription = sections.selectedRelease?.description,
            )
        }
    }

    private fun onDeferredSectionsComplete(lease: ReleaseWindowLease) {
        releaseWindowGate.release(lease)
        if (releaseWindowGate.isWindowCurrent(lease.pageGeneration, lease.windowToken) &&
            _state.value.sectionsLoad.phase == SectionsLoadPhase.Loading
        ) {
            _state.update {
                it.copy(
                    areSectionsPending = false,
                    sectionsLoad = it.sectionsLoad.copy(phase = SectionsLoadPhase.Failed),
                )
            }
        }
    }

    private fun RawDetailsState.withDeferredSections(
        releasesRead: ReleasesRead,
        sections: ResolvedReleaseSections?,
        readme: ReadmeRead,
        finishedLoad: SectionsLoad,
    ): RawDetailsState {
        val withReleases =
            if (sections != null) {
                applyResolvedReleaseSections(releasesRead.releases, sections)
            } else {
                this
            }
        return withReleases
            .copy(
                areSectionsPending = false,
                sectionsLoad = finishedLoad,
                releasesLoadFailed = releasesRead.failed,
            ).applyLoadedReadme(readme)
    }

    private fun RawDetailsState.applyResolvedReleaseSections(
        releases: List<GithubRelease>,
        sections: ResolvedReleaseSections,
    ): RawDetailsState =
        copy(
            allReleases = releases,
            releasePlatforms = platformsByRelease(releases),
            deviceBuildReleaseIds = sections.deviceBuildReleaseIds,
            releaseLines = releaseLines(releases),
            selectedRelease = sections.selectedRelease,
            selectedReleaseCategory = sections.selectedReleaseCategory,
            installableAssets = sections.installableAssets,
            primaryAsset = sections.primaryAsset,
            installedApp = sections.installedApp,
            stalledStableSinceDays = sections.insights.stalledStableSinceDays,
            mergedChangelog = sections.insights.mergedChangelog,
            mergedChangelogBaseTag = sections.insights.mergedChangelogBaseTag,
            latestStableHasInstallableAsset = sections.insights.latestStableHasInstallableAsset,
        )

    private fun RawDetailsState.applyLoadedReadme(readme: ReadmeRead): RawDetailsState =
        if (readme is ReadmeRead.Loaded) {
            copy(readmeMarkdown = readme.markdown, readmeLanguage = readme.language)
        } else {
            this
        }

    @Suppress("TooGenericExceptionCaught")
    private fun revalidateReleases(
        expectedPageGen: Long = releaseWindowGate.currentPageGeneration,
        expectedWindowToken: Long = releaseWindowGate.currentWindowToken,
    ) {
        val repo = _state.value.repository ?: return
        revalidateReleasesJob?.cancel()
        val job =
            sceneScope.launch {
                try {
                    val cached =
                        detailsRepository.getCachedReleases(
                            owner = repo.owner.login,
                            repo = repo.name,
                            sourceHost = sourceHostParam,
                        ) ?: return@launch
                    val ageMs = System.now().toEpochMilliseconds() - cached.cachedAtEpochMs
                    // A refresh that was cut off may have saved a newer list than the page shows.
                    if (ageMs < RELEASES_REVALIDATE_MIN_AGE_MS && cached.releases == _state.value.allReleases) return@launch

                    val freshReleases =
                        detailsRepository.getAllReleases(
                            owner = repo.owner.login,
                            repo = repo.name,
                            defaultBranch = repo.defaultBranch,
                            sourceHost = sourceHostParam,
                            bypassCache = ageMs >= RELEASES_REVALIDATE_MIN_AGE_MS,
                        )
                    if (freshReleases.isEmpty()) return@launch
                    checkForWindowsZip(repo, freshReleases)
                    if (!releaseWindowGate.isWindowCurrent(expectedPageGen, expectedWindowToken)) return@launch

                    showReleases(freshReleases)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.debug("Release re-read failed for ${repo.name}: ${t.message}")
                }
            }
        revalidateReleasesJob = job
        job.invokeOnCompletion {
            if (revalidateReleasesJob === job) revalidateReleasesJob = null
        }
    }

    private fun RawDetailsState.withFreshReleases(
        freshReleases: List<GithubRelease>,
        target: GithubRelease? = null,
    ): RawDetailsState {
        val carried =
            target ?: selectedRelease?.let { prev ->
                freshReleases.firstOrNull { it.id == prev.id }
                    ?: freshReleases.firstOrNull { it.tagName == prev.tagName }
            }
        val newSelected =
            carried
                ?: freshReleases.firstInCategory(selectedReleaseCategory)
                ?: freshReleases.firstOrNull { !it.isEffectivelyPreRelease() }
                ?: freshReleases.firstOrNull()
        val category =
            when {
                carried != null -> selectedReleaseCategory
                newSelected?.isEffectivelyPreRelease() == true -> ReleaseCategory.PRE_RELEASE
                newSelected != null -> ReleaseCategory.STABLE
                else -> selectedReleaseCategory
            }
        val (installable, primary) = recomputeAssetsForRelease(newSelected, installedApp)
        val insights = computeReleaseInsights(freshReleases, installedApp)
        val releaseChanged = newSelected?.id != selectedRelease?.id
        return copy(
            allReleases = freshReleases,
            releasePlatforms = platformsByRelease(freshReleases),
            deviceBuildReleaseIds = deviceBuildReleaseIds(freshReleases),
            releaseLines = releaseLines(freshReleases),
            selectedRelease = newSelected,
            selectedReleaseCategory = category,
            installableAssets = installable,
            primaryAsset = carried?.assets?.firstOrNull { it.name == pickedAssetName } ?: primary,
            stalledStableSinceDays = insights.stalledStableSinceDays,
            mergedChangelog = insights.mergedChangelog,
            mergedChangelogBaseTag = insights.mergedChangelogBaseTag,
            latestStableHasInstallableAsset = insights.latestStableHasInstallableAsset,
            whatsNewTranslation = if (releaseChanged) TranslationState() else whatsNewTranslation,
            whatsNewMeasuredHeightPx = if (releaseChanged) null else whatsNewMeasuredHeightPx,
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun fetchRefreshedRepository(
        repo: GithubRepoSummary,
        cooledDown: Boolean,
        nowMs: Long,
    ): GithubRepoSummary {
        val owner = repo.owner.login
        val name = repo.name
        return when {
            sourceHostParam != null -> {
                detailsRepository.getRepositoryByOwnerAndName(
                    owner = owner,
                    name = name,
                    sourceHost = sourceHostParam,
                )
            }

            cooledDown -> {
                repo
            }

            else -> {
                try {
                    // The backend doesn't send hasIssues yet, so a missing value must not turn issues back on.
                    val refreshed = detailsRepository.refreshRepository(owner, name)
                    refreshed.copy(hasIssues = refreshed.hasIssues && repo.hasIssues)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RefreshException) {
                    logger.warn("Refresh: repository re-poll failed (${e.kind}): ${e.message}")
                    recordRefreshCooldown(e, nowMs)
                    repo
                }
            }
        }
    }

    private fun recordRefreshCooldown(
        e: RefreshException,
        nowMs: Long,
    ) {
        if (e.kind != RefreshError.COOLDOWN && e.kind != RefreshError.BUDGET_EXHAUSTED) return
        val cooldownUntil = e.retryAfterSeconds?.let { sec -> nowMs + sec * 1000L } ?: return
        _state.update { it.copy(refreshCooldownUntilEpochMs = cooldownUntil) }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun refresh() {
        val repo = _state.value.repository
        if (_state.value.isRefreshing || repo == null) return
        val lease = releaseWindowGate.tryAcquireOrPreemptInitial(ReleaseWindowOwner.Refresh) ?: return
        initialLoadJob?.cancel()
        latestPreviewJob?.cancel()
        revalidateReleasesJob?.cancel()
        refreshJob?.cancel()

        val nowMs = System.now().toEpochMilliseconds()
        val cooledDown = _state.value.refreshCooldownUntilEpochMs?.let { it > nowMs } == true

        _state.update { it.copy(isRefreshing = true) }
        val job =
            sceneScope.launch(UserRetry) {
                try {
                    executeRefresh(
                        repo = repo,
                        cooledDown = cooledDown,
                        nowMs = nowMs,
                        lease = lease,
                    )
                } catch (e: GatewayAccessDeniedException) {
                    if (!releaseWindowGate.isActive(lease)) return@launch
                    releaseWindowGate.release(lease)
                    logger.warn("Refresh blocked by gateway: ${e.failureCode.wireName}")
                    _state.update {
                        it.copy(isRefreshing = false, isLoading = false, areSectionsPending = false, accessNotice = e.notice)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RefreshException) {
                    if (!releaseWindowGate.isActive(lease)) return@launch
                    releaseWindowGate.release(lease)
                    logger.warn("Refresh failed (${e.kind}): ${e.message}")
                    recordRefreshCooldown(e, System.now().toEpochMilliseconds())
                    _state.update { it.copy(isRefreshing = false) }
                    _events.send(DetailsEvent.OnRefreshError(kind = e.kind, retryAfterSeconds = e.retryAfterSeconds))
                } catch (t: Throwable) {
                    if (!releaseWindowGate.isActive(lease)) return@launch
                    releaseWindowGate.release(lease)
                    logger.error("Refresh failed: ${t.message}")
                    _state.update { it.copy(isRefreshing = false) }
                    _events.send(DetailsEvent.OnRefreshError(kind = RefreshError.GENERIC))
                } finally {
                    releaseWindowGate.release(lease)
                }
            }
        refreshJob = job
        job.invokeOnCompletion { onRefreshComplete(lease) }
    }

    // Clears the spinner of a cancelled refresh as well, which skips the catch blocks above.
    private fun onRefreshComplete(lease: ReleaseWindowLease) {
        releaseWindowGate.release(lease)
        if (!releaseWindowGate.isWindowCurrent(lease.pageGeneration, lease.windowToken)) return
        _state.update { it.copy(isRefreshing = false) }
        // The refresh took the place of the first load, so that one starts again when the refresh brought nothing.
        if (!initialLoadCompleted && _state.value.accessNotice == null && viewModelScope.isActive) loadInitial()
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun executeRefresh(
        repo: GithubRepoSummary,
        cooledDown: Boolean,
        nowMs: Long,
        lease: ReleaseWindowLease,
    ) {
        val refreshed = fetchRefreshedRepository(repo, cooledDown, nowMs)
        if (!releaseWindowGate.isActive(lease)) return
        // Taken only now, so a refresh that fails before this point leaves a running README read alone.
        val needsReadme = autoLoadSections != false && _state.value.readmeMarkdown == null
        val readmeToken = if (needsReadme) releaseWindowGate.nextReadmeToken() else null
        val owner = repo.owner.login
        val name = repo.name
        kotlinx.coroutines.coroutineScope {
            val releasesDeferred = async { readFreshReleasesForRefresh(owner, name, refreshed.defaultBranch) }
            val statsDeferred = async { readStats(owner, name) }
            val readmeDeferred = async { if (needsReadme) readReadme(refreshed) else null }
            val freshReleases = releasesDeferred.await()
            val freshStats = statsDeferred.await()
            val freshReadme = readmeDeferred.await()
            freshReleases?.let { checkForWindowsZip(refreshed, it) }
            if (!releaseWindowGate.isActive(lease)) return@coroutineScope

            if (freshReleases == null) {
                _events.send(DetailsEvent.OnRefreshError(kind = RefreshError.UPSTREAM))
            }
            val applyReadme =
                freshReadme != null &&
                    readmeToken != null &&
                    releaseWindowGate.isReadmeCurrent(lease.pageGeneration, readmeToken)
            val previousSelectedId = _state.value.selectedRelease?.id
            initialLoadCompleted = true
            releaseWindowGate.release(lease)
            applyRefreshState(
                refreshed = refreshed,
                freshReleases = freshReleases,
                freshStats = freshStats,
                freshReadme = if (applyReadme) freshReadme else null,
            )
            observeInstalledApp(refreshed.id)
            loadReviewsPreview(refreshed)
            if (_state.value.selectedRelease?.id != previousSelectedId) {
                whatsNewTranslationJob?.cancel()
                maybeAutoTranslate(
                    readmeBody = null,
                    releaseDescription = _state.value.selectedRelease?.description,
                )
            }
            freshReleases?.takeIf { it.isNotEmpty() }?.let { syncLibraryUpdateState(it) }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun readFreshReleasesForRefresh(
        owner: String,
        name: String,
        defaultBranch: String,
    ): List<GithubRelease>? =
        try {
            detailsRepository.getAllReleases(
                owner = owner,
                repo = name,
                defaultBranch = defaultBranch,
                sourceHost = sourceHostParam,
                bypassCache = true,
                allowStale = false,
                preferDirectSource = true,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warn("Refresh: getAllReleases failed: ${t.message}")
            null
        }

    private fun applyRefreshState(
        refreshed: GithubRepoSummary,
        freshReleases: List<GithubRelease>?,
        freshStats: zed.rainxch.details.domain.model.RepoStats?,
        freshReadme: ReadmeRead?,
    ) {
        _state.update { current ->
            val base = freshReleases?.let { current.withFreshReleases(it) } ?: current
            // Only a refresh that took the place of the first load finds the sections still loading.
            val isFirstLoad = current.sectionsLoad.phase == SectionsLoadPhase.Loading
            val releasesFailed = freshReleases == null && (isFirstLoad || current.releasesLoadFailed)
            val readmeFailed =
                if (freshReadme == null) current.sectionsLoad.readmeFailed else freshReadme is ReadmeRead.Failed
            val nextSectionsLoad =
                if (freshReleases != null || isFirstLoad) {
                    SectionsLoad().finish(releasesFailed = releasesFailed, readmeFailed = readmeFailed)
                } else {
                    current.sectionsLoad.copy(readmeFailed = readmeFailed)
                }
            val updated =
                base.copy(
                    isLoading = false,
                    areSectionsPending = false,
                    isRefreshing = false,
                    repository = refreshed,
                    releasesLoadFailed = releasesFailed,
                    stats = freshStats ?: current.stats,
                    sectionsLoad = nextSectionsLoad,
                )
            if (freshReadme != null) updated.applyLoadedReadme(freshReadme) else updated
        }
    }

    private fun observeGatewayStatus() {
        sceneScope.launch {
            userSessionRepository.isUserLoggedIn().collect { loggedIn ->
                if (!loggedIn) return@collect
                val previous =
                    _state.getAndUpdate { current ->
                        if (current.accessNotice == GatewayAccessNotice.AuthRequired) {
                            current.copy(accessNotice = null)
                        } else {
                            current
                        }
                    }
                if (previous.accessNotice == GatewayAccessNotice.AuthRequired) onSignInNoticeAnswered()
            }
        }
        val observer = gatewayStatusObserver ?: return
        sceneScope.launch {
            observer.statusFlow.collect { status ->
                val previous =
                    _state.getAndUpdate { current ->
                        val shouldClear =
                            when (current.accessNotice) {
                                GatewayAccessNotice.AuthRequired -> !status.isAnonymousDirectRestricted
                                is GatewayAccessNotice.CooldownActive -> status.activeCooldowns == 0
                                null -> false
                            }
                        if (shouldClear) current.copy(accessNotice = null) else current
                    }
                if (previous.accessNotice == GatewayAccessNotice.AuthRequired && !status.isAnonymousDirectRestricted) {
                    onSignInNoticeAnswered()
                }
            }
        }
    }

    private fun onSignInNoticeAnswered() {
        retryAfterSignIn = true
        if (!isSceneLeft) resumeUnfinishedReads()
    }

    // Best-effort: a failed sync must not fail the refresh that read these releases.
    private suspend fun syncLibraryUpdateState(freshReleases: List<GithubRelease>) {
        val installed = _state.value.installedApp ?: return
        try {
            installedAppsRepository
                .getAppsByRepoId(installed.repoId)
                .forEach { app ->
                    installedAppsRepository.checkForUpdatesWithReleases(
                        packageName = app.packageName,
                        releases = freshReleases,
                    )
                }
            // observeInstalledApp already hands the UI the rewritten row. What it does not move is
            // the selected release, so open the new update target as loadInitial would.
            val refreshed = installedAppsRepository.getAppByPackage(installed.packageName)
            val updateStateChanged = refreshed != null && updateSnapshotChanged(installed, refreshed)
            val updateTarget =
                _state.value.allReleases
                    .takeIf { updateStateChanged && !hasUserPickedRelease }
                    ?.updateTargetOf(refreshed)
                    ?.takeIf { it.id != _state.value.selectedRelease?.id }
            if (refreshed != null && updateTarget != null) {
                val anchor = refreshed.installedAssetName ?: refreshed.latestAssetName ?: refreshed.pendingInstallAssetName
                val (assets, primary) = recomputeAssetsForRelease(updateTarget, refreshed, anchor)
                val category =
                    if (updateTarget.isEffectivelyPreRelease()) {
                        ReleaseCategory.PRE_RELEASE
                    } else {
                        ReleaseCategory.STABLE
                    }
                whatsNewTranslationJob?.cancel()
                _state.update { state ->
                    state.copy(
                        installedApp = refreshed,
                        selectedRelease = updateTarget,
                        selectedReleaseCategory = category,
                        installableAssets = assets,
                        primaryAsset = primary,
                        whatsNewTranslation = TranslationState(),
                        whatsNewMeasuredHeightPx = null,
                    )
                }
                maybeAutoTranslate(readmeBody = null, releaseDescription = updateTarget.description)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warn("Refresh: library update sync failed: ${t.message}")
        }
    }

    private fun updateSnapshotChanged(
        previous: InstalledApp,
        refreshed: InstalledApp,
    ): Boolean =
        refreshed.isUpdateAvailable != previous.isUpdateAvailable ||
            refreshed.latestVersion != previous.latestVersion ||
            refreshed.latestReleaseId != previous.latestReleaseId ||
            refreshed.latestAssetId != previous.latestAssetId ||
            refreshed.latestAssetDigest != previous.latestAssetDigest

    private fun maybeAutoTranslate(
        readmeBody: String?,
        releaseDescription: String?,
    ) {
        if (readmeBody.isNullOrBlank() && releaseDescription.isNullOrBlank()) return
        if (isSceneLeft) {
            unfinishedReads += UnfinishedRead.AutoTranslation
            return
        }
        // A job that still reads the settings has not started the README yet, so its successor takes that over.
        val readmeText = readmeBody ?: _state.value.readmeMarkdown.takeIf { autoTranslateJob?.isActive == true }
        autoTranslateJob?.cancel()
        autoTranslateJob =
            sceneScope.launch {
                val target = autoTranslateTarget() ?: return@launch
                val sourceLanguage = _state.value.readmeLanguage

                val readme =
                    readmeText?.takeIf { body ->
                        shouldAutoTranslate(
                            text = body,
                            targetLanguage = target,
                            sourceLanguage = sourceLanguage,
                            alreadyTranslated = _state.value.aboutTranslation.translatedText != null,
                        )
                    }
                if (readme != null) translateAbout(deviceTranslationTarget(target), notifyFailure = false)

                val releaseNotes =
                    releaseDescription?.takeIf { notes ->
                        notes == _state.value.selectedRelease?.description &&
                            shouldAutoTranslate(
                                text = notes,
                                targetLanguage = target,
                                sourceLanguage = sourceLanguage,
                                alreadyTranslated = _state.value.whatsNewTranslation.translatedText != null,
                            )
                    }
                if (releaseNotes != null) translateWhatsNew(deviceTranslationTarget(target), notifyFailure = false)
            }
    }

    private suspend fun autoTranslateTarget(): String? =
        try {
            if (!tweaksRepository.getAutoTranslateEnabled().first()) {
                null
            } else {
                autoTranslateTargetLanguage(
                    explicitTarget = tweaksRepository.getAutoTranslateTargetLang().first(),
                    appLanguage = tweaksRepository.getAppLanguage().first(),
                    deviceLanguage = translationRepository.getDeviceLanguageCode(),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.debug("Auto-translate skipped: could not read the settings (${t.message})")
            null
        }

    private fun translateAbout(
        targetLanguageCode: String,
        notifyFailure: Boolean = true,
    ) {
        val readme = _state.value.readmeMarkdown ?: return
        aboutTranslationJob?.cancel()
        aboutTranslationJob =
            translateContent(
                text = readme,
                targetLanguageCode = targetLanguageCode,
                updateState = { ts -> _state.update { it.copy(aboutTranslation = ts) } },
                getCurrentState = { _state.value.aboutTranslation },
                notifyFailure = notifyFailure,
            )
    }

    private fun translateWhatsNew(
        targetLanguageCode: String,
        notifyFailure: Boolean = true,
    ) {
        val description = _state.value.selectedRelease?.description ?: return
        whatsNewTranslationJob?.cancel()
        whatsNewTranslationJob =
            translateContent(
                text = description,
                targetLanguageCode = targetLanguageCode,
                updateState = { ts -> _state.update { it.copy(whatsNewTranslation = ts) } },
                getCurrentState = { _state.value.whatsNewTranslation },
                notifyFailure = notifyFailure,
            )
    }

    private fun translateContent(
        text: String,
        targetLanguageCode: String,
        updateState: (TranslationState) -> Unit,
        getCurrentState: () -> TranslationState,
        notifyFailure: Boolean,
    ): Job =
        sceneScope.launch {
            try {
                updateState(
                    getCurrentState().copy(
                        isTranslating = true,
                        error = null,
                        targetLanguageCode = targetLanguageCode,
                    ),
                )

                val result =
                    translationRepository.translate(
                        text = text,
                        targetLanguage = targetLanguageCode,
                    )

                val langDisplayName =
                    SupportedLanguages.all
                        .find { it.code == targetLanguageCode }
                        ?.displayName
                        ?: targetLanguageCode

                updateState(
                    TranslationState(
                        isTranslating = false,
                        translatedText = result.translatedText,
                        isShowingTranslation = true,
                        targetLanguageCode = targetLanguageCode,
                        targetLanguageDisplayName = langDisplayName,
                        detectedSourceLanguage = result.detectedSourceLanguage,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Translation failed: ${e.message}")
                updateState(
                    getCurrentState().copy(
                        isTranslating = false,
                        error = if (notifyFailure) getString(Res.string.translation_failed) else null,
                    ),
                )
                if (notifyFailure) {
                    _events.send(
                        DetailsEvent.OnMessage(getString(Res.string.translation_failed)),
                    )
                }
            }
        }

    fun onSceneEntered() {
        isSceneLeft = false
        resumeUnfinishedReads()
    }

    private fun resumeUnfinishedReads() {
        val current = _state.value
        val needsReload =
            hasLoadedInitialData &&
                !initialLoadCompleted &&
                initialLoadJob?.isActive != true &&
                refreshJob?.isActive != true &&
                current.errorMessage == null &&
                current.accessNotice == null
        if (needsReload) {
            loadInitial()
        } else if (initialLoadCompleted) {
            resumeCutOffReads()
            if (retryAfterSignIn) retryFailedSections()
        }
    }

    private fun resumeCutOffReads() {
        val cutOff = unfinishedReads
        unfinishedReads = emptySet()
        val repo = _state.value.repository ?: return
        if (UnfinishedRead.SecondaryFields in cutOff) {
            resumeSecondaryReads(repo)
        } else if (UnfinishedRead.Reviews in cutOff) {
            loadReviewsPreview(repo)
        }
        if (UnfinishedRead.Refresh in cutOff) {
            refresh()
        } else if (UnfinishedRead.Revalidation in cutOff) {
            revalidateReleases()
        }
        if (UnfinishedRead.WindowsZip in cutOff && windowsZip == null) askForWindowsZipAgain(repo)
        if (UnfinishedRead.Sections in cutOff) loadDeferredSections()
        if (UnfinishedRead.ReleasesRetry in cutOff) retryReleases()
        resumeTranslations(cutOff)
    }

    private fun resumeTranslations(cutOff: Set<UnfinishedRead>) {
        val current = _state.value
        if (UnfinishedRead.AutoTranslation in cutOff) {
            maybeAutoTranslate(current.readmeMarkdown, current.selectedRelease?.description)
            return
        }
        if (UnfinishedRead.AboutTranslation in cutOff) {
            current.aboutTranslation.targetLanguageCode?.let { translateAbout(it, notifyFailure = false) }
        }
        if (UnfinishedRead.WhatsNewTranslation in cutOff) {
            current.whatsNewTranslation.targetLanguageCode?.let { translateWhatsNew(it, notifyFailure = false) }
        }
    }

    private fun retryFailedSections() {
        retryAfterSignIn = false
        val sections = _state.value.sectionsLoad
        if (sections.phase == SectionsLoadPhase.Failed || sections.readmeFailed) loadDeferredSections()
    }

    private fun resumeSecondaryReads(repo: GithubRepoSummary) {
        launchSecondaryFieldCollectors(
            repo = repo,
            autoLoad = autoLoadSections != false && _state.value.readmeMarkdown == null,
            pageGen = releaseWindowGate.currentPageGeneration,
            readmeToken = releaseWindowGate.nextReadmeToken(),
        )
    }

    private enum class UnfinishedRead {
        SecondaryFields,
        Reviews,
        Revalidation,
        Refresh,
        WindowsZip,
        Sections,
        ReleasesRetry,
        AutoTranslation,
        AboutTranslation,
        WhatsNewTranslation,
    }

    // A refresh takes over the README read, so both start again after it was cut off.
    private fun runningReads(): Set<UnfinishedRead> =
        mapOf(
            UnfinishedRead.SecondaryFields to listOf(secondaryFieldsJob, refreshJob),
            UnfinishedRead.Reviews to listOf(reviewsJob),
            UnfinishedRead.Revalidation to listOf(revalidateReleasesJob),
            UnfinishedRead.Refresh to listOf(refreshJob),
            UnfinishedRead.WindowsZip to listOf(windowsZipRetryJob),
            UnfinishedRead.Sections to listOf(deferredSectionsJob),
            UnfinishedRead.ReleasesRetry to listOf(retryReleasesJob),
            UnfinishedRead.AutoTranslation to listOf(autoTranslateJob),
            UnfinishedRead.AboutTranslation to listOf(aboutTranslationJob),
            UnfinishedRead.WhatsNewTranslation to listOf(whatsNewTranslationJob),
        ).filterValues { jobs -> jobs.any { it?.isActive == true } }.keys

    private fun cancelAllReadJobs() {
        initialLoadJob?.cancel()
        initialLoadJob = null
        installedAppSyncJob?.cancel()
        installedAppSyncJob = null
        latestPreviewJob?.cancel()
        latestPreviewJob = null
        deferredSectionsJob?.cancel()
        deferredSectionsJob = null
        secondaryFieldsJob?.cancel()
        secondaryFieldsJob = null
        refreshJob?.cancel()
        refreshJob = null
        retryReleasesJob?.cancel()
        retryReleasesJob = null
        revalidateReleasesJob?.cancel()
        revalidateReleasesJob = null
        windowsZipRetryJob?.cancel()
        windowsZipRetryJob = null
        autoTranslateJob?.cancel()
        autoTranslateJob = null
        aboutTranslationJob?.cancel()
        aboutTranslationJob = null
        whatsNewTranslationJob?.cancel()
        whatsNewTranslationJob = null
        reviewsJob?.cancel()
        reviewsJob = null
        apkInspectJob?.cancel()
        apkInspectJob = null
    }

    fun cancelExclusiveReads() {
        isSceneLeft = true
        releaseWindowGate.advancePageGeneration()
        unfinishedReads += runningReads()
        cancelAllReadJobs()
        _state.update { current ->
            val resetLoad =
                if (current.sectionsLoad.phase == SectionsLoadPhase.Loading) {
                    SectionsLoad()
                } else {
                    current.sectionsLoad
                }
            current.copy(
                isLoading = false,
                areSectionsPending = false,
                isRefreshing = false,
                releasesLoadFailed = current.releasesLoadFailed || current.isRetryingReleases,
                isRetryingReleases = false,
                isApkInspectLoading = false,
                sectionsLoad = resetLoad,
                aboutTranslation = current.aboutTranslation.copy(isTranslating = false),
                whatsNewTranslation = current.whatsNewTranslation.copy(isTranslating = false),
            )
        }
    }

    private companion object {
        const val OBTAINIUM_REPO_ID: Long = 523534328
        const val APP_MANAGER_REPO_ID: Long = 268006778
        const val STALLED_STABLE_THRESHOLD_DAYS = 180
        const val PREVIEW_REVIEW_COUNT = 3

        const val NO_ORCHESTRATOR_KEY = ""
    }
}
