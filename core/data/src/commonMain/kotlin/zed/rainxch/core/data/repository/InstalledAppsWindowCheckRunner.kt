package zed.rainxch.core.data.repository

import io.ktor.client.HttpClient
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.dao.UpdateHistoryDao
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.mappers.toReleaseWindow
import zed.rainxch.core.data.mappers.toUpdateCheckWindow
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.shouldFallbackToGithubOrRethrow
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.scheduling.UpdateWindowChecker
import zed.rainxch.core.data.scheduling.UpdateWindowFetcher
import zed.rainxch.core.data.scheduling.WindowCheckOutcome
import zed.rainxch.core.data.scheduling.WindowCheckRequest
import zed.rainxch.core.data.scheduling.WindowFetchResult
import zed.rainxch.core.data.update.UpdateGateway
import zed.rainxch.core.data.update.UpdateSnapshot
import zed.rainxch.core.data.update.UpdateStore
import zed.rainxch.core.data.update.storedResult
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.smart_detect.MatchingPreview
import zed.rainxch.core.domain.model.update.RefreshedReleaseResult
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.utils.AssetFilter
import zed.rainxch.core.domain.utils.ResolvedRelease
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

private const val RELEASE_WINDOW = 50
private const val HEX_RADIX = 16
private const val NETWORK_CONTEXT_OWNER = "UpdateTasks"
private const val LOCAL_PREPROCESS_CONCURRENCY = 16

// Owns release-window execution, parked-install settling, unmanaged caller-fed checks,
// and matching preview so InstalledAppsRepositoryImpl stays focused on CRUD and delegation.
@Suppress("LongParameterList", "TooGenericExceptionCaught")
internal class InstalledAppsWindowCheckRunner(
    private val installedAppsDao: InstalledAppDao,
    private val installer: Installer,
    private val clientProvider: GitHubClientProvider,
    private val backendApiClient: BackendApiClient,
    private val forgejoClientRegistry: ForgejoClientRegistry,
    private val packageMonitor: PackageMonitor,
    private val digestVerifier: DigestVerifier,
    private val logger: KomiStoreLogger,
    private val windowFetcher: UpdateWindowFetcher,
    private val updateStore: UpdateStore,
    private val diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
    gateway: NetworkGateway? = null,
    tokenStore: TokenStore? = null,
    private val httpClientOverride: HttpClient? = null,
    private val historyDao: UpdateHistoryDao? = null,
) : UpdateWindowChecker {
    private val httpClient: HttpClient get() = httpClientOverride ?: clientProvider.client
    private val networkRunner = GatewayNetworkRunner(gateway, tokenStore)
    private val localPreprocessSemaphore = Semaphore(LOCAL_PREPROCESS_CONCURRENCY)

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
            installedAppsDao = installedAppsDao,
            packageMonitor = packageMonitor,
            digestVerifier = digestVerifier,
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
        val context =
            NetworkAttemptContext(
                operationId = request.operationId,
                owner = NETWORK_CONTEXT_OWNER,
                attemptId = "window",
                parentOperationId = request.parentOperationId,
                demand = request.demand,
                userInitiated = request.userInitiated,
                demandProvider = request.demandProvider,
                userInitiatedProvider = request.userInitiatedProvider,
                residency = RequestResidency.BackgroundResident,
            )
        val recheckEnabled: suspend () -> Boolean = {
            installedAppsDao.getAppByPackage(request.packageName)?.updateCheckEnabled == true
        }
        return when (
            val fetchResult =
                windowFetcher.fetchWindowWithCallbacks(
                    app = snapshot.app,
                    context = context,
                    onWait = request.onWait,
                    onGranted = request.onGranted,
                    beforeNetwork = { request.beforeNetwork() && recheckEnabled() },
                )
        ) {
            is WindowFetchResult.Releases -> {
                WindowCheckOutcome.Completed(
                    updateGateway.check(
                        snapshot = snapshot,
                        releases = fetchResult.releases,
                        recordUnmatched = true,
                        operationId = request.operationId,
                    ),
                )
            }

            WindowFetchResult.CheckDisabled -> {
                WindowCheckOutcome.CheckDisabled
            }

            is WindowFetchResult.TerminalFailure -> {
                logger.warn("Release window fetch failed for ${request.packageName}: ${fetchResult.failure.reasonCode}")
                if (fetchResult.failure.code !in TRANSIENT_FAILURE_CODES) {
                    updateStore.markChecked(request.packageName)
                }
                WindowCheckOutcome.Failed(fetchResult.failure)
            }
        }
    }

    @Suppress("ReturnCount")
    private suspend fun prepareWindowCheck(request: WindowCheckRequest): WindowCheckPreparation {
        val stored = installedAppsDao.getAppByPackage(request.packageName) ?: return WindowCheckPreparation.PackageNotTracked
        if (!stored.updateCheckEnabled) return WindowCheckPreparation.CheckDisabled
        val snapshot = settleSnapshot(stored) ?: return WindowCheckPreparation.PackageNotTracked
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
            checkStoredApp(
                stored = stored,
                packageName = packageName,
                recordUnmatched = false,
                operationId = newDiagnosticOperationId(),
            ) { app ->
                releases.toUpdateCheckWindow(
                    includePreReleases = app.includePreReleases,
                    limit = RELEASE_WINDOW,
                    installedVersion = app.installedVersion,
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
        val app = installedAppsDao.getAppByPackage(packageName) ?: return null
        val releases =
            if (app.sourceHost != null) {
                fetchForgejoWindow(networkRunner, forgejoClientRegistry, app.sourceHost, app)
            } else {
                networkRunner.runGithub(
                    owner = NETWORK_CONTEXT_OWNER,
                    operationId = "resolve-tracked:$packageName",
                    source = NetworkSource.UpdateCheck,
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    demand = TaskDemand.ForegroundNeeded,
                    userInitiated = true,
                ) {
                    fetchGithubReleaseWindowResult(
                        httpClient,
                        app.repoOwner,
                        app.repoName,
                        app.includePreReleases,
                        RELEASE_WINDOW,
                        app.installedVersion,
                    ).getOrThrow()
                }
            }
        return if (releases.isEmpty()) null else updateGateway.resolveTrackedRelease(app, releases)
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
        val releases =
            fetchPreviewReleaseWindow(
                owner = owner,
                repo = repo,
                includePreReleases = includePreReleases,
            )
        if (releases.isEmpty()) return MatchingPreview(release = null, matchedAssets = emptyList())

        val candidates = if (filter != null && !fallbackToOlderReleases) releases.take(1) else releases
        for (release in candidates) {
            val installable = release.assets.filter { installer.isAssetInstallable(it.name) }
            val matched = if (filter == null) installable else installable.filter { filter.matches(it.name) }
            if (matched.isNotEmpty()) return MatchingPreview(release = release, matchedAssets = matched)
        }
        return MatchingPreview(release = releases.firstOrNull(), matchedAssets = emptyList())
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

    private suspend fun checkStoredApp(
        stored: InstalledAppEntity,
        packageName: String,
        recordUnmatched: Boolean,
        operationId: String,
        window: suspend (InstalledAppEntity) -> List<GithubRelease>,
    ): UpdateCheckResult {
        val snapshot = settleSnapshot(stored) ?: return upToDateResult()
        return try {
            val releases = window(snapshot.app)
            updateGateway.check(snapshot, releases, recordUnmatched, operationId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to check updates for $packageName", e)
            updateStore.markChecked(packageName)
            storedResult(snapshot.app)
        }
    }

    private suspend fun fetchPreviewReleaseWindow(
        owner: String,
        repo: String,
        includePreReleases: Boolean,
    ): List<GithubRelease> {
        val signedIn = networkRunner.isGithubSignedIn()
        val backendResult =
            networkRunner.runBackendResult(
                owner = NETWORK_CONTEXT_OWNER,
                operationId = "preview-rel:$owner/$repo",
                source = NetworkSource.Browse,
                trafficClass = NetworkTrafficClass.InteractiveUi,
                demand = TaskDemand.ForegroundNeeded,
                userInitiated = true,
                hasNextHop = signedIn,
            ) {
                backendApiClient.getReleases(owner, repo, perPage = RELEASE_WINDOW)
            }
        val backendReleases =
            backendResult.fold(
                onSuccess = { it },
                onFailure = { error ->
                    if (!shouldFallbackToGithubOrRethrow(error, signedIn)) throw error
                    null
                },
            )
        return if (backendReleases != null) {
            backendReleases.toReleaseWindow(includePreReleases)
        } else {
            networkRunner.runGithub(
                owner = NETWORK_CONTEXT_OWNER,
                operationId = "preview-rel-gh:$owner/$repo",
                source = NetworkSource.Browse,
                trafficClass = NetworkTrafficClass.InteractiveUi,
                demand = TaskDemand.ForegroundNeeded,
                userInitiated = true,
                isSignedInOverride = signedIn,
            ) {
                fetchGithubReleaseWindowResult(
                    httpClient,
                    owner,
                    repo,
                    includePreReleases,
                    RELEASE_WINDOW,
                ).getOrThrow()
            }
        }
    }
}

private suspend fun fetchForgejoWindow(
    networkRunner: GatewayNetworkRunner,
    forgejoClientRegistry: ForgejoClientRegistry,
    host: String,
    app: InstalledAppEntity,
): List<GithubRelease> {
    val client = forgejoClientRegistry.clientFor(host)
    val releases =
        networkRunner
            .runForgejoResult(
                host = host,
                owner = NETWORK_CONTEXT_OWNER,
                operationId = "resolve-tracked-fj:$host/${app.repoOwner}/${app.repoName}",
                source = NetworkSource.UpdateCheck,
                trafficClass = NetworkTrafficClass.InteractiveUi,
                demand = TaskDemand.ForegroundNeeded,
                userInitiated = true,
            ) {
                client.getReleases(app.repoOwner, app.repoName, perPage = RELEASE_WINDOW)
            }.getOrThrow()
    return releases.toReleaseWindow(app.includePreReleases, app.installedVersion)
}

private fun upToDateResult(): UpdateCheckResult = UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)

private fun nextRunnerOperationId(): String = Random.nextLong().toULong().toString(HEX_RADIX)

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
