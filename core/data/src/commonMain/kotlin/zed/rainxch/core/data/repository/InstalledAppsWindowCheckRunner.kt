package zed.rainxch.core.data.repository

import io.ktor.client.HttpClient
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.mappers.toReleaseWindow
import zed.rainxch.core.data.mappers.toUpdateCheckWindow
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.shouldFallbackToGithubOrRethrow
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.UpdateHop
import zed.rainxch.core.data.scheduling.UpdateWindowChecker
import zed.rainxch.core.data.scheduling.UpdateWindowFetcher
import zed.rainxch.core.data.scheduling.WindowCheckOutcome
import zed.rainxch.core.data.scheduling.WindowCheckRequest
import zed.rainxch.core.data.scheduling.WindowHopResult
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
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.utils.AssetFilter
import zed.rainxch.core.domain.utils.ResolvedRelease
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

private const val RELEASE_WINDOW = 50
private const val HEX_RADIX = 16
private const val NETWORK_CONTEXT_OWNER = "UpdateTasks"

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
) : UpdateWindowChecker {
    private val httpClient: HttpClient get() = clientProvider.client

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
        val stored = installedAppsDao.getAppByPackage(request.packageName) ?: return WindowCheckOutcome.PackageNotTracked
        if (!stored.updateCheckEnabled) return WindowCheckOutcome.CheckDisabled
        val snapshot = settleSnapshot(stored) ?: return WindowCheckOutcome.PackageNotTracked
        val hops = windowFetcher.routeFor(snapshot.app)
        if (request.hopIndex !in hops.indices) {
            updateStore.markChecked(request.packageName)
            return WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable, detail = "routeExhausted"))
        }
        request.onHostSelected(hops[request.hopIndex].host)
        val context =
            NetworkAttemptContext(
                operationId = request.operationId,
                owner = NETWORK_CONTEXT_OWNER,
                attemptId = "window",
                parentOperationId = request.parentOperationId,
                demand = request.demand,
                userInitiated = request.userInitiated,
            )
        val hopResult =
            windowFetcher.fetchHop(
                app = snapshot.app,
                hopIndex = request.hopIndex,
                context = context,
                onHostSelected = request.onHostSelected,
            )
        return handleHopResult(request, snapshot, hops, hopResult)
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
                releases.toUpdateCheckWindow(includePreReleases = app.includePreReleases, limit = RELEASE_WINDOW)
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
                fetchForgejoWindow(forgejoClientRegistry, logger, app.sourceHost, app)
            } else {
                fetchGithubReleaseWindow(httpClient, app.repoOwner, app.repoName, app.includePreReleases, RELEASE_WINDOW)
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
                backendApiClient = backendApiClient,
                httpClient = httpClient,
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

    private suspend fun handleHopResult(
        request: WindowCheckRequest,
        snapshot: UpdateSnapshot,
        hops: List<UpdateHop>,
        hopResult: WindowHopResult,
    ): WindowCheckOutcome =
        when (hopResult) {
            is WindowHopResult.SwitchHop -> {
                val nextIndex = request.hopIndex + 1
                if (nextIndex < hops.size) {
                    WindowCheckOutcome.AdvanceHop(nextHopIndex = nextIndex, host = hops[nextIndex].host)
                } else {
                    logger.warn("Release window hops exhausted for ${request.packageName}: ${hopResult.code.wireName}")
                    updateStore.markChecked(request.packageName)
                    WindowCheckOutcome.Failed(TaskFailure(code = hopResult.code, retryAfterMs = hopResult.retryAfterMs))
                }
            }

            is WindowHopResult.DeferUntil -> {
                WindowCheckOutcome.DeferUntil(monotonicAtMs = hopResult.monotonicAtMs, reason = hopResult.reason)
            }

            is WindowHopResult.WaitSignal -> {
                WindowCheckOutcome.WaitSignal(bucketId = hopResult.bucketId, reason = hopResult.reason)
            }

            is WindowHopResult.TerminalFailure -> {
                logger.warn("Release window fetch failed for ${request.packageName}: ${hopResult.failure.reasonCode}")
                updateStore.markChecked(request.packageName)
                WindowCheckOutcome.Failed(hopResult.failure)
            }

            is WindowHopResult.Releases -> {
                WindowCheckOutcome.Completed(
                    updateGateway.check(
                        snapshot = snapshot,
                        releases = hopResult.releases,
                        recordUnmatched = true,
                        operationId = request.operationId,
                    ),
                )
            }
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
}

private suspend fun fetchPreviewReleaseWindow(
    backendApiClient: BackendApiClient,
    httpClient: HttpClient,
    owner: String,
    repo: String,
    includePreReleases: Boolean,
): List<GithubRelease> {
    val backendResult = backendApiClient.getReleases(owner, repo, perPage = RELEASE_WINDOW)
    val backendReleases =
        backendResult.fold(
            onSuccess = { it },
            onFailure = { error ->
                if (!shouldFallbackToGithubOrRethrow(error)) return emptyList()
                null
            },
        )
    return if (backendReleases != null) {
        backendReleases.toReleaseWindow(includePreReleases)
    } else {
        fetchGithubReleaseWindow(httpClient, owner, repo, includePreReleases, RELEASE_WINDOW)
    }
}

@Suppress("TooGenericExceptionCaught")
private suspend fun fetchForgejoWindow(
    forgejoClientRegistry: ForgejoClientRegistry,
    logger: KomiStoreLogger,
    host: String,
    app: InstalledAppEntity,
): List<GithubRelease> {
    val client = forgejoClientRegistry.clientFor(host)
    return try {
        client
            .getReleases(app.repoOwner, app.repoName, perPage = RELEASE_WINDOW)
            .getOrNull()
            ?.toReleaseWindow(app.includePreReleases)
            ?: emptyList()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.error("Forgejo fetch failed for $host/${app.repoOwner}/${app.repoName}", e)
        emptyList()
    }
}

private fun upToDateResult(): UpdateCheckResult = UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)

private fun nextRunnerOperationId(): String = Random.nextLong().toULong().toString(HEX_RADIX)
