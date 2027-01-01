package zed.rainxch.core.data.repository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.dao.UpdateHistoryDao
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.mappers.toRawUpdateCheckWindow
import zed.rainxch.core.data.network.BackendException
import zed.rainxch.core.data.scheduling.MonotonicClock
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.UpdateWindowChecker
import zed.rainxch.core.data.scheduling.UpdateWindowFetcher
import zed.rainxch.core.data.scheduling.WindowCheckOutcome
import zed.rainxch.core.data.scheduling.WindowCheckRequest
import zed.rainxch.core.data.update.LocalProbePort
import zed.rainxch.core.data.update.SourceObservationIngress
import zed.rainxch.core.data.update.UpdateGateway
import zed.rainxch.core.data.update.UpdateSnapshot
import zed.rainxch.core.data.update.UpdateStore
import zed.rainxch.core.data.update.storedResult
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.smart_detect.MatchingPreview
import zed.rainxch.core.domain.model.update.RefreshedReleaseResult
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.update.ObservationFetchOptions
import zed.rainxch.core.domain.update.ObservationFetchOutcome
import zed.rainxch.core.domain.update.RepoObservationTarget
import zed.rainxch.core.domain.update.SourceContractProfile
import zed.rainxch.core.domain.utils.AssetFilter
import zed.rainxch.core.domain.utils.ResolvedRelease
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.TimeSource

private const val RELEASE_WINDOW = 50
private const val LOCAL_PREPROCESS_CONCURRENCY = 16

// Owns release-window execution, parked-install settling, unmanaged caller-fed checks,
// and matching preview, routing all network observations through SourceObservationIngress.
@Suppress("LongParameterList", "TooGenericExceptionCaught")
internal class InstalledAppsWindowCheckRunner(
    private val installedAppsDao: InstalledAppDao,
    private val installer: Installer,
    private val packageMonitor: PackageMonitor,
    private val digestVerifier: DigestVerifier,
    private val logger: KomiStoreLogger,
    private val windowFetcher: UpdateWindowFetcher,
    private val updateStore: UpdateStore,
    private val diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
    gateway: NetworkGateway? = null,
    private val historyDao: UpdateHistoryDao? = null,
    observationIngressOverride: SourceObservationIngress? = null,
    localProbePortOverride: LocalProbePort? = null,
    monotonicClock: MonotonicClock = WallFallbackMonotonicClock,
    appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : UpdateWindowChecker {
    private val localPreprocessSemaphore = Semaphore(LOCAL_PREPROCESS_CONCURRENCY)

    private val observationIngress: SourceObservationIngress =
        observationIngressOverride
            ?: SourceObservationIngress(
                windowFetcher = windowFetcher,
                gateway = gateway,
                monotonicClock = monotonicClock,
                appScope = appScope,
            )

    private val localProbePort: LocalProbePort =
        localProbePortOverride
            ?: LocalProbePort(
                packageMonitor = packageMonitor,
                digestVerifier = digestVerifier,
                logger = logger.withTag("LocalProbePort"),
            )

    private val parkedInstallSettler =
        ParkedInstallSettler(
            dao = installedAppsDao,
            packageMonitor = packageMonitor,
            digestVerifier = digestVerifier,
            discard = { packageName, path ->
                ParkedFileCleanup.discardParkedInstallRow(
                    packageName = packageName,
                    expectedPath = path,
                    installedAppsDao = installedAppsDao,
                    updateStore = updateStore,
                    logger = logger,
                )
            },
            rewriteRow = updateStore::rewriteRow,
            historyDao = historyDao,
        )

    private val updateGateway =
        UpdateGateway(
            localProbePort = localProbePort,
            installer = installer,
            store = updateStore,
            logger = logger.withTag("UpdateGateway"),
            reporter = diagnosticReporter,
        )

    @Suppress("ReturnCount")
    override suspend fun check(request: WindowCheckRequest): WindowCheckOutcome {
        val prepared = localPreprocessSemaphore.withPermit { prepareWindowCheck(request) }
        val snapshot =
            when (prepared) {
                is WindowCheckPreparation.Ready -> prepared.snapshot
                WindowCheckPreparation.PackageNotTracked -> return WindowCheckOutcome.PackageNotTracked
                WindowCheckPreparation.CheckDisabled -> return WindowCheckOutcome.CheckDisabled
            }
        val outcome =
            observationIngress.fetchWindowWithContext(
                target =
                    RepoObservationTarget(
                        sourceHost = snapshot.app.sourceHost,
                        owner = snapshot.app.repoOwner,
                        repo = snapshot.app.repoName,
                        allowAnonGithubDirect = true,
                    ),
                options =
                    ObservationFetchOptions(
                        demand = request.demand,
                        userInitiated = request.userInitiated,
                        residency = RequestResidency.BackgroundResident,
                        onWait = request.onWait,
                        onGranted = request.onGranted,
                        beforeNetwork = { request.beforeNetwork() && isCheckEnabled(request.packageName) },
                    ),
                operationId = request.operationId,
                parentOperationId = request.parentOperationId,
                demandProvider = request.demandProvider,
                userInitiatedProvider = request.userInitiatedProvider,
            )
        return when (outcome) {
            is ObservationFetchOutcome.Success -> {
                WindowCheckOutcome.Completed(
                    updateGateway.check(
                        snapshot = snapshot,
                        batch = outcome.batch,
                        recordUnmatched = true,
                        operationId = request.operationId,
                        userInitiated = request.userInitiated,
                        directGitHubFallback = buildDirectGitHubFallback(snapshot, request),
                    ),
                )
            }

            ObservationFetchOutcome.Skipped -> {
                WindowCheckOutcome.CheckDisabled
            }

            is ObservationFetchOutcome.Failed -> {
                logger.warn("Release window fetch failed for ${request.packageName}: ${outcome.failure.reasonCode}")
                if (outcome.failure.code !in TRANSIENT_FAILURE_CODES) {
                    updateStore.markChecked(request.packageName)
                }
                WindowCheckOutcome.Failed(outcome.failure)
            }
        }
    }

    private suspend fun isCheckEnabled(packageName: String): Boolean =
        installedAppsDao.getAppByPackage(packageName)?.updateCheckEnabled == true

    private fun buildDirectGitHubFallback(
        snapshot: UpdateSnapshot,
        request: WindowCheckRequest,
    ): (suspend () -> zed.rainxch.core.domain.update.ObservationBatch?)? {
        if (!snapshot.app.sourceHost.isNullOrBlank()) return null
        return {
            val directOutcome =
                observationIngress.fetchWindowWithContext(
                    target =
                        RepoObservationTarget(
                            sourceHost = null,
                            owner = snapshot.app.repoOwner,
                            repo = snapshot.app.repoName,
                            allowAnonGithubDirect = true,
                            directGithubOnly = true,
                        ),
                    options =
                        ObservationFetchOptions(
                            demand = request.demand,
                            userInitiated = request.userInitiated,
                            residency = RequestResidency.BackgroundResident,
                            bypassCache = true,
                            beforeNetwork = { request.beforeNetwork() && isCheckEnabled(request.packageName) },
                        ),
                    operationId = "${request.operationId}:direct-gh",
                    parentOperationId = request.parentOperationId,
                    demandProvider = request.demandProvider,
                    userInitiatedProvider = request.userInitiatedProvider,
                )
            (directOutcome as? ObservationFetchOutcome.Success)?.batch
        }
    }

    @Suppress("ReturnCount")
    private suspend fun prepareWindowCheck(request: WindowCheckRequest): WindowCheckPreparation {
        val stored = installedAppsDao.getAppByPackage(request.packageName) ?: return WindowCheckPreparation.PackageNotTracked
        val snapshot = settleSnapshot(stored) ?: return WindowCheckPreparation.PackageNotTracked
        if (!snapshot.app.updateCheckEnabled) return WindowCheckPreparation.CheckDisabled
        return WindowCheckPreparation.Ready(snapshot)
    }

    suspend fun checkUnmanagedWithReleases(
        packageName: String,
        releases: List<GithubRelease>,
    ): UpdateCheckResult {
        val stored = installedAppsDao.getAppByPackage(packageName)
        return if (stored == null || !stored.updateCheckEnabled) {
            upToDateResult()
        } else {
            val snapshot = settleSnapshot(stored) ?: return upToDateResult()
            // The page does not say whether its list came from GitHub or from our server, so it counts as a copy.
            val profile =
                snapshot.app.sourceHost?.let(SourceContractProfile::forgejo)
                    ?: SourceContractProfile.komiBackend()
            val batch =
                observationIngress.admitMemoryReleases(
                    releases = releases.toRawUpdateCheckWindow(limit = RELEASE_WINDOW),
                    sourceProfile = profile,
                )
            if (batch == null) {
                storedResult(snapshot.app)
            } else {
                val request =
                    WindowCheckRequest(
                        packageName = packageName,
                        operationId = newDiagnosticOperationId(),
                        demand = TaskDemand.ForegroundNeeded,
                        userInitiated = true,
                    )
                updateGateway.check(
                    snapshot = snapshot,
                    batch = batch,
                    recordUnmatched = false,
                    operationId = request.operationId,
                    userInitiated = request.userInitiated,
                    directGitHubFallback = buildDirectGitHubFallback(snapshot, request),
                )
            }
        }
    }

    suspend fun recordRefreshedRelease(
        packageName: String,
        release: GithubRelease,
        asset: GithubAsset,
    ): RefreshedReleaseResult {
        val snapshot = updateStore.snapshot(packageName)
        return if (snapshot == null || !snapshot.app.updateCheckEnabled) {
            RefreshedReleaseResult.NotTracked
        } else {
            RefreshedReleaseResult.Judged(
                updateGateway.checkForced(
                    snapshot = snapshot,
                    release = release,
                    asset = asset,
                    operationId = nextRunnerOperationId(),
                ),
            )
        }
    }

    suspend fun resolveTrackedRelease(packageName: String): ResolvedRelease? {
        val snapshot = updateStore.snapshot(packageName) ?: return null
        val app = snapshot.app
        val outcome =
            observationIngress.fetchWindow(
                target =
                    RepoObservationTarget(
                        sourceHost = app.sourceHost,
                        owner = app.repoOwner,
                        repo = app.repoName,
                        allowAnonGithubDirect = true,
                    ),
                options =
                    ObservationFetchOptions(
                        demand = TaskDemand.ForegroundNeeded,
                        userInitiated = true,
                        residency = RequestResidency.BackgroundResident,
                    ),
            )
        return when (outcome) {
            is ObservationFetchOutcome.Success -> updateGateway.resolveTrackedRelease(snapshot, outcome.batch)
            ObservationFetchOutcome.Skipped -> null
            is ObservationFetchOutcome.Failed -> throwObservationFailure(outcome.failure)
        }
    }

    @Suppress("ReturnCount")
    suspend fun previewMatchingAssets(
        owner: String,
        repo: String,
        regex: String?,
        includePreReleases: Boolean,
        fallbackToOlderReleases: Boolean,
    ): MatchingPreview {
        val parseResult = AssetFilter.parse(regex)
        if (parseResult != null && parseResult.isFailure) {
            return MatchingPreview(
                release = null,
                matchedAssets = emptyList(),
                regexError = parseResult.exceptionOrNull()?.message,
            )
        }
        val filter = parseResult?.getOrNull()
        val outcome =
            observationIngress.fetchWindowWithContext(
                target =
                    RepoObservationTarget(
                        sourceHost = null,
                        owner = owner,
                        repo = repo,
                        allowAnonGithubDirect = false,
                    ),
                options =
                    ObservationFetchOptions(
                        demand = TaskDemand.ForegroundNeeded,
                        userInitiated = true,
                        residency = RequestResidency.BackgroundResident,
                    ),
                operationId = "preview-rel:$owner/$repo",
                parentOperationId = null,
                demandProvider = null,
                userInitiatedProvider = null,
            )
        val batch =
            when (outcome) {
                is ObservationFetchOutcome.Success -> outcome.batch
                ObservationFetchOutcome.Skipped -> return MatchingPreview(release = null, matchedAssets = emptyList())
                is ObservationFetchOutcome.Failed -> throwObservationFailure(outcome.failure)
            }
        val channelReleases =
            batch.releases
                .filter { includePreReleases || !it.isEffectivelyPreRelease }
                .map { it.toGithubRelease() }
        if (channelReleases.isEmpty()) return MatchingPreview(release = null, matchedAssets = emptyList())

        val candidates = if (filter != null && !fallbackToOlderReleases) channelReleases.take(1) else channelReleases
        for (release in candidates) {
            val installable = release.assets.filter { installer.isAssetInstallable(it.name) }
            val matched = if (filter == null) installable else installable.filter { filter.matches(it.name) }
            if (matched.isNotEmpty()) return MatchingPreview(release = release, matchedAssets = matched)
        }
        return MatchingPreview(release = channelReleases.firstOrNull(), matchedAssets = emptyList())
    }

    private suspend fun settleSnapshot(stored: InstalledAppEntity): UpdateSnapshot? {
        val settled =
            try {
                parkedInstallSettler.settleIfInstalled(stored)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to settle a parked install for ${stored.packageName}", e)
                stored
            }
        return updateStore.snapshot(settled.packageName)
    }
}

private object WallFallbackMonotonicClock : MonotonicClock {
    private val origin = TimeSource.Monotonic.markNow()
    override val sleepWakeGeneration: StateFlow<Long> = MutableStateFlow(0L)

    override fun nowMs(): Long = origin.elapsedNow().inWholeMilliseconds

    override fun wallNowMs(): Long = Clock.System.now().toEpochMilliseconds()
}

private const val MILLIS_PER_SECOND = 1_000L
private const val HTTP_NOT_FOUND = 404

private fun throwObservationFailure(failure: TaskFailure): Nothing =
    when (failure.code) {
        FailureCode.CooldownActive -> {
            throw RateLimitException(
                RateLimitInfo(
                    limit = 0,
                    remaining = 0,
                    resetTimestamp = 0L,
                    retryAfterSeconds = failure.retryAfterMs?.div(MILLIS_PER_SECOND),
                ),
            )
        }

        FailureCode.AuthRequired,
        FailureCode.ResourceStuck,
        -> {
            throw GatewayAccessDeniedException(
                notice = GatewayAccessNotice.AuthRequired,
                failureCode = failure.code,
                reason = failure.detail ?: failure.reasonCode,
            )
        }

        FailureCode.TargetNotFound -> {
            throw BackendException(HTTP_NOT_FOUND)
        }

        else -> {
            error("Release observation failed: ${failure.reasonCode}")
        }
    }

private fun upToDateResult(): UpdateCheckResult = UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)

private fun nextRunnerOperationId(): String = Random.nextLong().toHexString()

private val TRANSIENT_FAILURE_CODES =
    setOf(
        FailureCode.NetworkUnreachable,
        FailureCode.CooldownActive,
        FailureCode.ResourceStuck,
        FailureCode.AuthRequired,
    )

private sealed interface WindowCheckPreparation {
    data class Ready(
        val snapshot: UpdateSnapshot,
    ) : WindowCheckPreparation

    data object PackageNotTracked : WindowCheckPreparation

    data object CheckDisabled : WindowCheckPreparation
}
