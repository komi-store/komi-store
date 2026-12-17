package zed.rainxch.core.data.services

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.download.AssetSourceGoneException
import zed.rainxch.core.data.download.AssetSourceRefetcher
import zed.rainxch.core.data.download.DownloadAttemptSnapshot
import zed.rainxch.core.data.download.DownloadDiagnostics
import zed.rainxch.core.data.download.DownloadFailureException
import zed.rainxch.core.data.download.DownloadFailureKind
import zed.rainxch.core.data.network.GithubAssetAuth
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.PendingInstallResolution
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.installation.pendingInstallResolution
import zed.rainxch.core.domain.model.installation.stageInstall
import zed.rainxch.core.domain.model.installation.withLatestSnapshot
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.DownloadTargetResolver
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.MultiSourceDownloader
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.PendingInstallNotifier
import zed.rainxch.core.domain.system.SystemInstallReconcileItem
import zed.rainxch.core.domain.system.SystemInstallReconcileOutcome
import zed.rainxch.core.domain.system.SystemInstallReconcileResult
import zed.rainxch.core.domain.system.SystemInstallReconciler
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.utils.AssetFileName
import zed.rainxch.core.domain.utils.VersionMath
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.Clock

@Suppress(
    "LargeClass",
    "LongParameterList",
    "TooManyFunctions",
    "TooGenericExceptionCaught",
    "ReturnCount",
    "ComplexCondition",
)
class DefaultDownloadOrchestrator(
    private val downloader: Downloader,
    private val multiSourceDownloader: MultiSourceDownloader,
    private val assetSourceRefetcher: AssetSourceRefetcher,
    private val digestVerifier: DigestVerifier,
    private val installer: Installer,
    private val installedAppsRepository: InstalledAppsRepository,
    private val pendingInstallNotifier: PendingInstallNotifier,
    private val appScope: CoroutineScope,
    private val systemInstallSerializer: SystemInstallSerializer,
    private val tokenStore: TokenStore,
    private val targetResolver: DownloadTargetResolver? = null,
    private val packageMonitor: PackageMonitor? = null,
    private val diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
) : DownloadOrchestrator,
    SystemInstallReconciler {
    private companion object {
        private const val DEFAULT_MAX_CONCURRENT = 3
        private val AUTH_API_RETRYABLE_FAILURE_CODES =
            setOf(FailureCode.NetworkUnreachable, FailureCode.Unexpected)
    }

    private val _downloads = MutableStateFlow<Map<String, OrchestratedDownload>>(emptyMap())
    override val downloads: StateFlow<Map<String, OrchestratedDownload>> = _downloads.asStateFlow()

    private val stateMutex = Mutex()

    // Bounds concurrent download/verify work; released before install or parking.
    private val downloadPermits = Semaphore(DEFAULT_MAX_CONCURRENT)

    private val activeJobs = mutableMapOf<String, Job>()

    private var orphanSweepStarted = false

    private val reconcileMutex = Mutex()
    private val inFlightInstalls = ConcurrentHashMap.newKeySet<String>()

    override fun observe(packageName: String): Flow<OrchestratedDownload?> =
        _downloads
            .map { it[packageName] }
            .distinctUntilChanged()

    override fun hasActiveUserDownload(): Boolean =
        _downloads.value.values.any { entry ->
            entry.stage == DownloadStage.Queued || entry.stage == DownloadStage.Downloading
        }

    override suspend fun enqueue(spec: DownloadSpec): String {
        val id = generateId()
        val lockedSpec = lockTargetDir(spec)
        val initial = buildInitialEntry(lockedSpec, id)
        var claimedForSweep: Set<String>? = null
        val job: Job
        stateMutex.withLock {
            val existing = _downloads.value[lockedSpec.packageName]
            if (existing != null && existing.stage != DownloadStage.Failed &&
                existing.stage != DownloadStage.Cancelled &&
                existing.stage != DownloadStage.Paused &&
                existing.stage != DownloadStage.Completed &&
                !existing.lostItsFile()
            ) {
                if (existing.installPolicy != lockedSpec.installPolicy &&
                    existing.installPolicy.priority < lockedSpec.installPolicy.priority
                ) {
                    _downloads.update { state ->
                        state + (lockedSpec.packageName to existing.copy(installPolicy = lockedSpec.installPolicy))
                    }
                }
                return existing.id
            }
            _downloads.update { it + (lockedSpec.packageName to initial) }
            if (!orphanSweepStarted) {
                orphanSweepStarted = true
                claimedForSweep =
                    _downloads.value.values
                        .map { AssetFileName.scoped(it.repoOwner, it.repoName, it.assetName) }
                        .toSet()
            }
            // Start lazily after registering in activeJobs so an immediate cancel() cannot miss this job.
            job = createDownloadJob(lockedSpec, id)
            activeJobs[lockedSpec.packageName] = job
        }

        claimedForSweep?.let(::launchOrphanSweep)
        job.start()
        return id
    }

    private suspend fun lockTargetDir(spec: DownloadSpec): DownloadSpec {
        val resolved = spec.targetDirSnapshot ?: targetResolver?.resolveForNewDownload()?.directoryPath
        return if (resolved != null && spec.targetDirSnapshot == null) {
            spec.copy(targetDirSnapshot = resolved)
        } else {
            spec
        }
    }

    private fun buildInitialEntry(
        spec: DownloadSpec,
        id: String,
    ): OrchestratedDownload =
        OrchestratedDownload(
            id = id,
            packageName = spec.packageName,
            repoOwner = spec.repoOwner,
            repoName = spec.repoName,
            repoId = spec.repoId,
            sourceHost = spec.sourceHost,
            repoOwnerAvatarUrl = spec.repoOwnerAvatarUrl,
            repoDescription = spec.repoDescription,
            displayAppName = spec.displayAppName,
            assetName = spec.asset.name,
            assetSize = spec.asset.size,
            assetId = spec.asset.id,
            assetDigest = spec.asset.digest,
            downloadUrl = spec.asset.downloadUrl,
            releaseTag = spec.releaseTag,
            releaseId = spec.releaseId,
            filePath = null,
            installPolicy = spec.installPolicy,
            stage = DownloadStage.Queued,
            progressPercent = null,
            targetDirSnapshot = spec.targetDirSnapshot,
        )

    private fun createDownloadJob(
        spec: DownloadSpec,
        id: String,
    ): Job =
        appScope.launch(start = CoroutineStart.LAZY) {
            val selfJob = coroutineContext[Job]
            try {
                runDownload(spec, id)
            } catch (e: CancellationException) {
                Logger.d { "Orchestrator: download cancelled for ${spec.packageName}" }
                throw e
            } catch (t: Throwable) {
                Logger.e(t) { "Orchestrator: download/install failed for ${spec.packageName}" }
                markFailed(spec.packageName, t.message, onlyId = id)
            } finally {
                clearActiveJob(spec.packageName, selfJob)
            }
        }

    private suspend fun clearActiveJob(
        packageName: String,
        job: Job?,
    ) {
        withContext(NonCancellable) {
            stateMutex.withLock {
                if (activeJobs[packageName] === job) {
                    activeJobs.remove(packageName)
                }
            }
        }
    }

    private fun launchOrphanSweep(claimed: Set<String>) {
        appScope.launch {
            try {
                val removed = downloader.reclaimOrphanedPartials(claimed)
                if (removed > 0) {
                    Logger.d { "Orchestrator: reclaimed $removed orphaned partial file(s)" }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(e) { "Orchestrator: orphan partial reclaim failed" }
            }
        }
    }

    private fun OrchestratedDownload.lostItsFile(): Boolean =
        (stage == DownloadStage.AwaitingInstall || stage == DownloadStage.Installing) &&
            filePath?.let { !java.io.File(it).exists() } == true

    private data class VerifiedDownload(
        val spec: DownloadSpec,
        val filePath: String,
    )

    private suspend fun runDownload(
        spec: DownloadSpec,
        id: String,
    ) {
        val verified =
            downloadPermits.withPermit {
                downloadAndVerify(spec, id)
            } ?: return

        val effectivePolicy =
            stateMutex.withLock {
                val current = _downloads.value[spec.packageName]
                if (current != null && current.id != id) return
                current?.installPolicy ?: spec.installPolicy
            }

        when (effectivePolicy) {
            InstallPolicy.AlwaysInstall -> {
                runInstall(verified.spec, verified.filePath, id)
            }

            InstallPolicy.InstallWhileForeground -> {
                parkForUser(verified.spec, verified.filePath, notify = false, id = id)
            }

            InstallPolicy.DeferUntilUserAction -> {
                parkForUser(verified.spec, verified.filePath, notify = true, id = id)
            }

            InstallPolicy.ExternalHandoff -> {
                updateEntry(spec.packageName, onlyId = id) {
                    it.copy(stage = DownloadStage.AwaitingInstall, filePath = verified.filePath)
                }
            }
        }
    }

    private suspend fun downloadAndVerify(
        spec: DownloadSpec,
        id: String,
    ): VerifiedDownload? {
        val scopedName =
            AssetFileName.scoped(
                owner = spec.repoOwner,
                repo = spec.repoName,
                originalName = spec.asset.name,
            )

        updateEntry(spec.packageName, onlyId = id) {
            it.copy(
                stage = DownloadStage.Downloading,
                bytesDownloaded = 0L,
                totalBytes = spec.asset.size.takeIf { size -> size > 0 },
            )
        }

        val effectiveSpec = fetchAsset(spec, scopedName, id)
        val filePath =
            (
                effectiveSpec.targetDirSnapshot?.let { downloader.getDownloadedFilePath(scopedName, it) }
                    ?: downloader.getDownloadedFilePath(scopedName)
            ) ?: error("Downloaded file missing: $scopedName")

        updateEntry(spec.packageName, onlyId = id) {
            it.copy(filePath = filePath, progressPercent = 100)
        }

        val verifiedPath =
            verifyDigestOrRefetch(
                spec = spec,
                effectiveSpec = effectiveSpec,
                scopedName = scopedName,
                initialFilePath = filePath,
                id = id,
            ) ?: return null

        return VerifiedDownload(spec = effectiveSpec, filePath = verifiedPath)
    }

    private suspend fun streamProgress(
        packageName: String,
        id: String,
        flow: Flow<DownloadProgress>,
    ) {
        flow.collect { progress ->
            updateEntry(packageName, onlyId = id) {
                it.copy(
                    progressPercent = progress.percent,
                    bytesDownloaded = progress.bytesDownloaded,
                    totalBytes = progress.totalBytes ?: it.totalBytes,
                )
            }
        }
    }

    private suspend fun retryViaAuthenticatedAssetApi(
        failure: Throwable,
        failedSpec: DownloadSpec,
        scopedName: String,
        identity: AssetIdentity,
        id: String,
    ) {
        if (!ProxyManager.isDirectAllowed(TrafficKind.RELEASE_ASSET)) throw failure
        val apiUrl = authenticatedGithubAssetUrl(failedSpec) ?: throw failure
        Logger.w(failure) {
            "Orchestrator: primary download failed for ${failedSpec.asset.name}, " +
                "retrying via authenticated GitHub asset API"
        }
        updateEntry(failedSpec.packageName, onlyId = id) {
            it.copy(bytesDownloaded = 0L, progressPercent = 0)
        }
        streamProgress(
            failedSpec.packageName,
            id,
            failedSpec.targetDirSnapshot?.let { downloader.download(apiUrl, scopedName, true, identity, it) }
                ?: downloader.download(apiUrl, scopedName, bypassMirror = true, identity = identity),
        )
    }

    private suspend fun fetchAsset(
        spec: DownloadSpec,
        scopedName: String,
        id: String,
    ): DownloadSpec {
        val identity =
            AssetIdentity(
                assetId = spec.asset.id,
                digest = spec.asset.digest,
                size = spec.asset.size,
            )
        return try {
            val flow =
                spec.targetDirSnapshot?.let { multiSourceDownloader.download(spec.asset.downloadUrl, scopedName, identity, it) }
                    ?: multiSourceDownloader.download(spec.asset.downloadUrl, scopedName, identity = identity)
            streamProgress(spec.packageName, id, flow)
            spec
        } catch (e: CancellationException) {
            throw e
        } catch (e: AssetSourceGoneException) {
            handleGoneAsset(spec, scopedName, identity, id, e)
        } catch (e: DownloadFailureException) {
            if (e.failureCode !in AUTH_API_RETRYABLE_FAILURE_CODES) throw e
            retryViaAuthenticatedAssetApi(e, spec, scopedName, identity, id)
            spec
        } catch (e: Throwable) {
            retryViaAuthenticatedAssetApi(e, spec, scopedName, identity, id)
            spec
        }
    }

    private suspend fun handleGoneAsset(
        spec: DownloadSpec,
        scopedName: String,
        identity: AssetIdentity,
        id: String,
        failure: AssetSourceGoneException,
    ): DownloadSpec {
        // The same-name replacement covers a rebuilt asset. A renamed one only shows up when
        // the app's tracked release is resolved again, so fall back to that before giving up.
        val refetchedRaw = assetSourceRefetcher.refetch(spec) ?: resolveTrackedReplacement(spec)
        if (refetchedRaw == null) {
            retryViaAuthenticatedAssetApi(failure, spec, scopedName, identity, id)
            return spec
        }
        val refetched = refetchedRaw.copy(targetDirSnapshot = spec.targetDirSnapshot)
        Logger.w(failure) {
            "Orchestrator: ${spec.asset.name} is no longer at ${spec.releaseTag}; " +
                "the repository now offers it at ${refetched.releaseTag}, retrying"
        }
        updateEntry(spec.packageName, onlyId = id) {
            it.copy(
                bytesDownloaded = 0L,
                progressPercent = 0,
                downloadUrl = refetched.asset.downloadUrl,
                assetSize = refetched.asset.size,
                assetId = refetched.asset.id,
                assetDigest = refetched.asset.digest,
                releaseTag = refetched.releaseTag,
                releaseId = refetched.releaseId,
            )
        }
        val refetchedIdentity =
            AssetIdentity(
                assetId = refetched.asset.id,
                digest = refetched.asset.digest,
                size = refetched.asset.size,
            )
        try {
            val flow =
                refetched.targetDirSnapshot?.let {
                    multiSourceDownloader.download(refetched.asset.downloadUrl, scopedName, refetchedIdentity, it)
                } ?: multiSourceDownloader.download(refetched.asset.downloadUrl, scopedName, identity = refetchedIdentity)
            streamProgress(spec.packageName, id, flow)
        } catch (retry: CancellationException) {
            throw retry
        } catch (retry: Exception) {
            retryViaAuthenticatedAssetApi(retry, refetched, scopedName, refetchedIdentity, id)
        }
        return refetched
    }

    private suspend fun verifyDigestOrRefetch(
        spec: DownloadSpec,
        effectiveSpec: DownloadSpec,
        scopedName: String,
        initialFilePath: String,
        id: String,
    ): String? {
        val expectedDigest = effectiveSpec.asset.digest
        val mismatch =
            if (expectedDigest != null) {
                digestVerifier.verify(initialFilePath, expectedDigest)
            } else {
                Logger.i { "No digest for ${effectiveSpec.asset.name}, skipping SHA-256 verification" }
                null
            }
        return if (mismatch == null) {
            initialFilePath
        } else {
            Logger.w {
                "Orchestrator: digest mismatch for ${spec.asset.name} ($mismatch); " +
                    "re-fetching from the source"
            }
            refetchAfterDigestMismatch(spec, effectiveSpec, scopedName, initialFilePath, id)
        }
    }

    private suspend fun discardCorruptDownload(
        failedFilePath: String,
        scopedName: String,
        targetDirSnapshot: String?,
    ) {
        runCatching { java.io.File(failedFilePath).delete() }
        try {
            if (targetDirSnapshot == null) {
                downloader.discardPartial(scopedName)
            } else {
                downloader.discardPartial(scopedName, targetDirSnapshot)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: failed to discard partial for $scopedName before re-fetch" }
        }
    }

    private suspend fun failDisallowedDirectDigestMismatch(
        spec: DownloadSpec,
        effectiveSpec: DownloadSpec,
        scopedName: String,
        id: String,
    ): String? {
        val error = IOException("Checksum mismatch for ${spec.asset.name}; direct refetch disabled by routing policy")
        DownloadDiagnostics.reportTransferFailed(
            reporter = diagnosticReporter,
            downloadId = scopedName,
            routeContext = DownloadDiagnostics.defaultRouteContext(effectiveSpec.asset.downloadUrl, isMirrorAttempt = true),
            snapshot =
                DownloadAttemptSnapshot(
                    lastHost = MirrorRewriter.extractHost(effectiveSpec.asset.downloadUrl),
                    resumeFrom = 0L,
                    bytesReceived = effectiveSpec.asset.size.coerceAtLeast(0L),
                ),
            error = error,
            failureKindOverride = DownloadFailureKind.DigestMismatch,
        )
        markFailed(spec.packageName, "Checksum mismatch - file may have been tampered with", onlyId = id)
        return null
    }

    private suspend fun refetchAfterDigestMismatch(
        spec: DownloadSpec,
        effectiveSpec: DownloadSpec,
        scopedName: String,
        failedFilePath: String,
        id: String,
    ): String? {
        discardCorruptDownload(failedFilePath, scopedName, effectiveSpec.targetDirSnapshot)
        if (!ProxyManager.isDirectAllowed(TrafficKind.RELEASE_ASSET)) {
            return failDisallowedDirectDigestMismatch(spec, effectiveSpec, scopedName, id)
        }
        updateEntry(spec.packageName, onlyId = id) {
            it.copy(progressPercent = 0, bytesDownloaded = 0L)
        }
        val sourceUrl = authenticatedGithubAssetUrl(effectiveSpec) ?: effectiveSpec.asset.downloadUrl
        val identity =
            AssetIdentity(
                assetId = effectiveSpec.asset.id,
                digest = effectiveSpec.asset.digest,
                size = effectiveSpec.asset.size,
            )
        try {
            val flow =
                effectiveSpec.targetDirSnapshot?.let { downloader.download(sourceUrl, scopedName, true, identity, it) }
                    ?: downloader.download(sourceUrl, scopedName, bypassMirror = true, identity = identity)
            streamProgress(spec.packageName, id, flow)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Logger.e(t) { "Orchestrator: source re-fetch failed for ${spec.asset.name}" }
            markFailed(spec.packageName, t.message, onlyId = id)
            return null
        }
        val refetchedPath =
            (
                effectiveSpec.targetDirSnapshot?.let { downloader.getDownloadedFilePath(scopedName, it) }
                    ?: downloader.getDownloadedFilePath(scopedName)
            ) ?: error("Downloaded file missing after re-fetch: $scopedName")
        val stillMismatched =
            effectiveSpec.asset.digest?.let { digestVerifier.verify(refetchedPath, it) }
        return if (stillMismatched != null) {
            Logger.w {
                "Orchestrator: digest still mismatched after the source re-fetch for " +
                    "${spec.asset.name}: $stillMismatched"
            }
            runCatching { java.io.File(refetchedPath).delete() }
            markFailed(
                spec.packageName,
                "Checksum mismatch — file may have been tampered with",
                onlyId = id,
            )
            null
        } else {
            updateEntry(spec.packageName, onlyId = id) {
                it.copy(filePath = refetchedPath, progressPercent = 100)
            }
            refetchedPath
        }
    }

    private suspend fun authenticatedGithubAssetUrl(spec: DownloadSpec): String? {
        if (spec.asset.id <= 0L) return null
        if (!GithubAssetAuth.isGithubHost(spec.asset.downloadUrl)) return null
        val signedIn =
            try {
                tokenStore
                    .currentToken()
                    ?.accessToken
                    ?.trim()
                    .isNullOrEmpty()
                    .not()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        if (!signedIn) return null
        return GithubAssetAuth.assetApiUrl(spec.repoOwner, spec.repoName, spec.asset.id)
    }

    // The stored URL is stale, and the release no longer serves that exact asset name. Ask the
    // tracked-release resolver for whatever the app should install now and retry once with it,
    // but only inside the same release: the download may be a version picked in Details, and a
    // different tag would install one nobody chose.
    private suspend fun resolveTrackedReplacement(spec: DownloadSpec): DownloadSpec? =
        try {
            val resolved = installedAppsRepository.resolveTrackedRelease(spec.packageName)
            when {
                resolved == null -> {
                    Logger.w {
                        "Orchestrator: ${spec.packageName} has no tracked release after " +
                            "${spec.asset.name} went 404"
                    }
                    null
                }

                resolved.release.tagName != spec.releaseTag -> {
                    Logger.w {
                        "Orchestrator: ${spec.packageName} went 404 on ${spec.releaseTag}, but it " +
                            "tracks ${resolved.release.tagName}; not swapping releases"
                    }
                    null
                }

                resolved.primaryAsset.downloadUrl == spec.asset.downloadUrl -> {
                    null
                }

                else -> {
                    Logger.i {
                        "Orchestrator: ${spec.packageName} went 404 on ${spec.asset.name}; " +
                            "retrying with ${resolved.release.tagName}/${resolved.primaryAsset.name}"
                    }
                    spec.copy(
                        asset = resolved.primaryAsset,
                        releaseTag = resolved.release.tagName,
                        releaseId = resolved.release.id,
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: tracked-release fallback failed for ${spec.packageName}" }
            null
        }

    private suspend fun runInstall(
        spec: DownloadSpec,
        filePath: String,
        id: String,
    ) {
        inFlightInstalls += spec.packageName
        updateEntry(spec.packageName, onlyId = id) { it.copy(stage = DownloadStage.Installing) }
        val ext =
            spec.asset.name
                .substringAfterLast('.', "")
                .lowercase()
        var delegated = false
        var parkedTarget = false
        try {
            installer.ensurePermissionsOrThrow(ext)
            parkedTarget = parkTargetIdentity(spec, filePath)
            systemInstallSerializer.awaitFreeAndMarkPending(spec.packageName)
            val outcome = installer.install(filePath, ext)
            delegated = outcome == InstallOutcome.DELEGATED_TO_SYSTEM
            when (outcome) {
                InstallOutcome.COMPLETED -> {
                    systemInstallSerializer.markCompleted(spec.packageName)
                    try {
                        installedAppsRepository.setPendingInstallFilePath(spec.packageName, null)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logger.w(e) { "Orchestrator: failed to clear pending install path" }
                    }
                    pendingInstallNotifier.clearPending(spec.packageName)
                    updateEntry(spec.packageName, onlyId = id) {
                        it.copy(stage = DownloadStage.Completed, installOutcome = outcome)
                    }
                }

                InstallOutcome.DELEGATED_TO_SYSTEM -> {
                    Logger.i {
                        "Orchestrator: AlwaysInstall path returned DELEGATED_TO_SYSTEM " +
                            "for ${spec.packageName}; Completed-with-pending so DB row stays pending"
                    }
                    updateEntry(spec.packageName, onlyId = id) {
                        it.copy(stage = DownloadStage.Completed, installOutcome = outcome)
                    }
                }
            }
        } catch (e: CancellationException) {
            if (!delegated) systemInstallSerializer.markCompleted(spec.packageName)
            throw e
        } catch (t: Throwable) {
            if (!delegated) systemInstallSerializer.markCompleted(spec.packageName)
            if (parkedTarget) {
                runCatching { installedAppsRepository.updatePendingStatus(spec.packageName, false) }
                    .onFailure { Logger.w(it) { "Orchestrator: failed to clear pending for ${spec.packageName}" } }
            }
            Logger.e(t) { "Orchestrator: install failed for ${spec.packageName}" }
            markFailed(spec.packageName, t.message, onlyId = id)
        } finally {
            inFlightInstalls -= spec.packageName
        }
    }

    // Only callers that pass a release hand the install record to the orchestrator; Details writes its own.
    private suspend fun parkTargetIdentity(
        spec: DownloadSpec,
        filePath: String,
    ): Boolean {
        val releaseId = spec.releaseId ?: return false
        return try {
            val app = installedAppsRepository.getAppByPackage(spec.packageName) ?: return false
            val apkInfo = installer.getApkInfoExtractor().extractPackageInfo(filePath) ?: return false
            if (apkInfo.packageName != spec.packageName) return false
            installedAppsRepository.updateApp(
                app
                    .stageInstall(
                        releaseId = releaseId,
                        assetId = spec.asset.id,
                        assetDigest = spec.asset.digest,
                        releasePublishedAt =
                            app.latestReleasePublishedAt.takeIf { app.latestReleaseId == spec.releaseId },
                        startedAt = System.currentTimeMillis(),
                        pendingInstallVersionCode = apkInfo.versionCode,
                    ).withLatestSnapshot(
                        version = spec.releaseTag,
                        assetName = spec.asset.name,
                        assetUrl = spec.asset.downloadUrl,
                        versionName = apkInfo.versionName,
                        versionCode = apkInfo.versionCode,
                    ),
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: could not park install target for ${spec.packageName}" }
            false
        }
    }

    private suspend fun parkForUser(
        spec: DownloadSpec,
        filePath: String,
        notify: Boolean,
        id: String,
    ) {
        val downloadedDigest =
            try {
                digestVerifier.computeSha256(filePath)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(e) { "Orchestrator: could not hash the parked file for ${spec.packageName}" }
                null
            }
        val releasePublishedAt = parkedReleasePublishedAt(spec)
        val parkedVersionCode = parkedVersionCode(filePath, spec.packageName)
        try {
            installedAppsRepository.stageInstall(
                packageName = spec.packageName,
                path = filePath,
                version = spec.releaseTag,
                assetName = spec.asset.name,
                releaseId = spec.releaseId,
                assetId = spec.asset.id.takeIf { it > 0L },
                releasePublishedAt = releasePublishedAt,
                assetDigest = downloadedDigest,
                versionCode = parkedVersionCode,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "Orchestrator: failed to persist pending install path" }
            // Do not announce a park that the DB does not know about: without the path the row
            // can never be settled and the user sees a pending install that cannot finish.
            markFailed(spec.packageName, e.message, onlyId = id)
            return
        }
        if (notify) {
            pendingInstallNotifier.notifyPending(
                packageName = spec.packageName,
                repoOwner = spec.repoOwner,
                repoName = spec.repoName,
                appName = spec.displayAppName,
                versionTag = spec.releaseTag,
            )
        }
        updateEntry(spec.packageName, onlyId = id) { it.copy(stage = DownloadStage.AwaitingInstall) }
    }

    private suspend fun parkedVersionCode(
        filePath: String,
        packageName: String,
    ): Long? =
        try {
            installer.getApkInfoExtractor().extractPackageInfo(filePath)?.versionCode
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: could not extract version code for $packageName" }
            null
        }

    private suspend fun parkedReleasePublishedAt(spec: DownloadSpec): String? =
        try {
            installedAppsRepository
                .getAppByPackage(spec.packageName)
                ?.takeIf { spec.releaseId != null && it.latestReleaseId == spec.releaseId }
                ?.latestReleasePublishedAt
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: could not read the parked release timestamp" }
            null
        }

    override suspend fun downgradeToDeferred(packageName: String) {
        val shouldNotify: Boolean
        val notifySpec: NotifyData?
        stateMutex.withLock {
            val existing = _downloads.value[packageName] ?: return
            if (existing.installPolicy == InstallPolicy.ExternalHandoff) return
            when (existing.stage) {
                DownloadStage.Queued, DownloadStage.Downloading, DownloadStage.Paused -> {
                    _downloads.update { state ->
                        state + (
                            packageName to
                                existing.copy(
                                    installPolicy = InstallPolicy.DeferUntilUserAction,
                                )
                        )
                    }
                    shouldNotify = false
                    notifySpec = null
                }

                DownloadStage.AwaitingInstall -> {
                    val needsNotify =
                        existing.installPolicy == InstallPolicy.InstallWhileForeground
                    _downloads.update { state ->
                        state + (
                            packageName to
                                existing.copy(
                                    installPolicy = InstallPolicy.DeferUntilUserAction,
                                )
                        )
                    }
                    shouldNotify = needsNotify
                    notifySpec =
                        if (needsNotify) {
                            NotifyData(
                                packageName = existing.packageName,
                                repoOwner = existing.repoOwner,
                                repoName = existing.repoName,
                                appName = existing.displayAppName,
                                versionTag = existing.releaseTag,
                            )
                        } else {
                            null
                        }
                }

                DownloadStage.Installing,
                DownloadStage.Completed,
                DownloadStage.Cancelled,
                DownloadStage.Failed,
                -> {
                    shouldNotify = false
                    notifySpec = null
                }
            }
        }
        if (shouldNotify && notifySpec != null) {
            pendingInstallNotifier.notifyPending(
                packageName = notifySpec.packageName,
                repoOwner = notifySpec.repoOwner,
                repoName = notifySpec.repoName,
                appName = notifySpec.appName,
                versionTag = notifySpec.versionTag,
            )
        }
    }

    private data class NotifyData(
        val packageName: String,
        val repoOwner: String,
        val repoName: String,
        val appName: String,
        val versionTag: String,
    )

    override suspend fun cancel(packageName: String) {
        val job = stateMutex.withLock { activeJobs.remove(packageName) }
        job?.cancel()

        val entry = _downloads.value[packageName]
        if (entry != null) {
            val scopedName =
                AssetFileName.scoped(entry.repoOwner, entry.repoName, entry.assetName)
            try {
                downloader.cancelDownload(scopedName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(e) { "Orchestrator: cancelDownload failed for $scopedName" }
            }

            if (entry.stage == DownloadStage.AwaitingInstall) {
                // Cancelling the park must drop the parked identity and its start time too:
                // a leftover would be adopted by the next unrelated install.
                try {
                    installedAppsRepository.updatePendingStatus(packageName, false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w(e) { "Orchestrator: failed to clear pending identity on cancel" }
                }
                try {
                    installedAppsRepository.setPendingInstallFilePath(packageName, null)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w(e) { "Orchestrator: failed to clear pending path on cancel" }
                }
                try {
                    pendingInstallNotifier.clearPending(packageName)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w(e) { "Orchestrator: failed to clear notification on cancel" }
                }
            }
        }

        // The network call is only cut by cancelDownload above, so wait for the job after it, not before.
        job?.join()

        stateMutex.withLock {
            _downloads.update { state ->
                val current = state[packageName] ?: return@update state
                when (current.stage) {
                    DownloadStage.Queued, DownloadStage.Downloading, DownloadStage.Paused -> {
                        state + (packageName to current.copy(stage = DownloadStage.Paused))
                    }

                    else -> {
                        state - packageName
                    }
                }
            }
        }
    }

    override suspend fun resume(packageName: String) {
        val entry = _downloads.value[packageName] ?: return
        if (entry.stage != DownloadStage.Paused) return
        restart(entry)
    }

    override suspend fun retry(packageName: String) {
        val entry = _downloads.value[packageName] ?: return
        if (entry.stage != DownloadStage.Failed) return
        restart(entry)
    }

    private suspend fun restart(entry: OrchestratedDownload) {
        val spec =
            DownloadSpec(
                packageName = entry.packageName,
                repoOwner = entry.repoOwner,
                repoName = entry.repoName,
                repoId = entry.repoId,
                sourceHost = entry.sourceHost,
                repoOwnerAvatarUrl = entry.repoOwnerAvatarUrl,
                repoDescription = entry.repoDescription,
                asset =
                    GithubAsset(
                        id = entry.assetId,
                        name = entry.assetName,
                        contentType = "",
                        size = entry.assetSize,
                        downloadUrl = entry.downloadUrl,
                        digest = entry.assetDigest,
                    ),
                displayAppName = entry.displayAppName,
                installPolicy = entry.installPolicy,
                releaseTag = entry.releaseTag,
                releaseId = entry.releaseId,
                targetDirSnapshot = entry.targetDirSnapshot,
            )
        enqueue(spec)
    }

    override suspend fun discard(packageName: String) {
        val entry = _downloads.value[packageName]
        cancel(packageName)
        stateMutex.withLock {
            _downloads.update { it - packageName }
        }
        if (entry != null) {
            val scopedName =
                AssetFileName.scoped(entry.repoOwner, entry.repoName, entry.assetName)
            try {
                if (entry.targetDirSnapshot == null) {
                    downloader.discardPartial(scopedName)
                } else {
                    downloader.discardPartial(scopedName, entry.targetDirSnapshot)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(e) { "Orchestrator: discardPartial failed for $scopedName" }
            }
            if (entry.stage == DownloadStage.AwaitingInstall || entry.stage == DownloadStage.Failed) {
                entry.filePath?.let { path ->
                    try {
                        java.io
                            .File(path)
                            .takeIf { it.exists() }
                            ?.delete()
                    } catch (e: Exception) {
                        Logger.w(e) { "Orchestrator: could not delete finished file $path" }
                    }
                }
            }
            if (entry.stage == DownloadStage.Failed) {
                clearPendingRecordOnDiscard(packageName)
            }
        }
    }

    // cancel() only clears the pending record of a park that reached AwaitingInstall, so a park
    // that failed on its way there would keep an identity and a path no install can settle.
    private suspend fun clearPendingRecordOnDiscard(packageName: String) {
        clearPendingIdentityOnDiscard(packageName)
        clearPendingPathOnDiscard(packageName)
        clearPendingNotificationOnDiscard(packageName)
    }

    private suspend fun clearPendingIdentityOnDiscard(packageName: String) {
        try {
            installedAppsRepository.updatePendingStatus(packageName, false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: failed to clear pending identity on discard" }
        }
    }

    private suspend fun clearPendingPathOnDiscard(packageName: String) {
        try {
            installedAppsRepository.setPendingInstallFilePath(packageName, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: failed to clear pending path on discard" }
        }
    }

    private suspend fun clearPendingNotificationOnDiscard(packageName: String) {
        try {
            pendingInstallNotifier.clearPending(packageName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: failed to clear notification on discard" }
        }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "ReturnCount")
    override suspend fun reconcilePendingSystemInstalls(): SystemInstallReconcileResult =
        reconcileMutex.withLock {
            val pendingApps =
                try {
                    installedAppsRepository
                        .getAllInstalledApps()
                        .firstOrNull()
                        .orEmpty()
                        .filter { it.isPendingInstall }
                        .associateBy { it.packageName }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w(e) { "Orchestrator: system install reconciliation could not read pending rows" }
                    emptyMap()
                }

            val memoryEntries =
                _downloads.value.values
                    .filter {
                        it.installOutcome == InstallOutcome.DELEGATED_TO_SYSTEM ||
                            it.stage == DownloadStage.Installing
                    }.associateBy { it.packageName }

            val items = mutableListOf<SystemInstallReconcileItem>()
            val candidates = (pendingApps.keys + memoryEntries.keys).toSortedSet()
            for (packageName in candidates) {
                val entry = _downloads.value[packageName]
                val pendingApp =
                    pendingApps[packageName] ?: run {
                        try {
                            installedAppsRepository.getAppByPackage(packageName)?.takeIf { it.isPendingInstall }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Logger.w(e) { "Orchestrator: could not load pending row for $packageName" }
                            null
                        }
                    }
                items +=
                    reconcilePackage(
                        packageName = packageName,
                        entry = entry,
                        pendingApp = pendingApp,
                        memoryCandidate = memoryEntries[packageName] != null,
                        installInFlight = inFlightInstalls.contains(packageName),
                        monitor = packageMonitor,
                    )
            }
            SystemInstallReconcileResult(items)
        }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "ReturnCount")
    private suspend fun reconcilePackage(
        packageName: String,
        entry: OrchestratedDownload?,
        pendingApp: InstalledApp?,
        memoryCandidate: Boolean,
        installInFlight: Boolean,
        monitor: PackageMonitor?,
    ): SystemInstallReconcileItem {
        val targetVersionName =
            pendingApp?.pendingInstallVersion ?: pendingApp?.latestVersion ?: entry?.releaseTag
        val targetVersionCode = pendingApp?.pendingInstallVersionCode ?: pendingApp?.latestVersionCode

        if (installInFlight) {
            return SystemInstallReconcileItem(
                packageName = packageName,
                outcome = SystemInstallReconcileOutcome.STILL_PENDING,
                targetVersionName = targetVersionName,
                targetVersionCode = targetVersionCode,
                reason = "install command is still in flight",
            )
        }
        if (monitor == null) {
            return SystemInstallReconcileItem(
                packageName = packageName,
                outcome = SystemInstallReconcileOutcome.STILL_PENDING,
                targetVersionName = targetVersionName,
                targetVersionCode = targetVersionCode,
                reason = "package monitor is unavailable",
            )
        }

        val systemInfo =
            try {
                monitor.getInstalledPackageInfo(packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(e) { "Orchestrator: could not query installed package $packageName" }
                return SystemInstallReconcileItem(
                    packageName = packageName,
                    outcome = SystemInstallReconcileOutcome.STILL_PENDING,
                    targetVersionName = targetVersionName,
                    targetVersionCode = targetVersionCode,
                    reason = "installed package query failed",
                )
            }
        val installed = systemInfo?.takeIf { it.isInstalled }

        if (pendingApp != null) {
            val resolution = pendingApp.pendingInstallResolution(installed)
            if (resolution is PendingInstallResolution.Reached) {
                if (!settlePendingRow(pendingApp, resolution, entry)) {
                    return SystemInstallReconcileItem(
                        packageName = packageName,
                        outcome = SystemInstallReconcileOutcome.STILL_PENDING,
                        targetVersionName = targetVersionName,
                        targetVersionCode = targetVersionCode,
                        installedVersionName = installed?.versionName,
                        installedVersionCode = installed?.versionCode,
                        reason = "pending row settlement failed",
                    )
                }
                return SystemInstallReconcileItem(
                    packageName = packageName,
                    outcome = SystemInstallReconcileOutcome.SETTLED,
                    targetVersionName = targetVersionName,
                    targetVersionCode = targetVersionCode,
                    installedVersionName = installed?.versionName,
                    installedVersionCode = installed?.versionCode,
                )
            }

            val handedOff = pendingApp.pendingInstallStartedAt != null || memoryCandidate
            if (!handedOff) {
                return SystemInstallReconcileItem(
                    packageName = packageName,
                    outcome = SystemInstallReconcileOutcome.STILL_PENDING,
                    targetVersionName = targetVersionName,
                    targetVersionCode = targetVersionCode,
                    installedVersionName = installed?.versionName,
                    installedVersionCode = installed?.versionCode,
                    reason = "parked install has not been handed to the system installer",
                )
            }
            if (!isDefinitelyUnreached(pendingApp, installed)) {
                return SystemInstallReconcileItem(
                    packageName = packageName,
                    outcome = SystemInstallReconcileOutcome.STILL_PENDING,
                    targetVersionName = targetVersionName,
                    targetVersionCode = targetVersionCode,
                    installedVersionName = installed?.versionName,
                    installedVersionCode = installed?.versionCode,
                    reason = "system version does not prove the install was cancelled",
                )
            }
            if (!rollbackPendingRow(pendingApp, entry)) {
                return SystemInstallReconcileItem(
                    packageName = packageName,
                    outcome = SystemInstallReconcileOutcome.STILL_PENDING,
                    targetVersionName = targetVersionName,
                    targetVersionCode = targetVersionCode,
                    installedVersionName = installed?.versionName,
                    installedVersionCode = installed?.versionCode,
                    reason = "pending row rollback failed",
                )
            }
            finishMemoryRollback(packageName, entry, memoryCandidate)
            return SystemInstallReconcileItem(
                packageName = packageName,
                outcome = SystemInstallReconcileOutcome.RETURNED_TO_PARKED,
                targetVersionName = targetVersionName,
                targetVersionCode = targetVersionCode,
                installedVersionName = installed?.versionName,
                installedVersionCode = installed?.versionCode,
            )
        }

        // No pending row: the in-memory delegated/Installing entry is the only source.
        val memoryEntry =
            entry
                ?: return SystemInstallReconcileItem(
                    packageName = packageName,
                    outcome = SystemInstallReconcileOutcome.STILL_PENDING,
                    reason = "no pending install state available",
                )
        val memoryVerdict = memoryEntryTargetVerdict(memoryEntry, installed)
        return when (memoryVerdict) {
            true -> {
                finishMemorySettlementOnly(packageName, memoryEntry)
                SystemInstallReconcileItem(
                    packageName = packageName,
                    outcome = SystemInstallReconcileOutcome.SETTLED,
                    targetVersionName = targetVersionName,
                    targetVersionCode = targetVersionCode,
                    installedVersionName = installed?.versionName,
                    installedVersionCode = installed?.versionCode,
                )
            }

            false -> {
                finishMemoryRollback(packageName, memoryEntry, memoryCandidate = true)
                SystemInstallReconcileItem(
                    packageName = packageName,
                    outcome = SystemInstallReconcileOutcome.RETURNED_TO_PARKED,
                    targetVersionName = targetVersionName,
                    targetVersionCode = targetVersionCode,
                    installedVersionName = installed?.versionName,
                    installedVersionCode = installed?.versionCode,
                )
            }

            null -> {
                SystemInstallReconcileItem(
                    packageName = packageName,
                    outcome = SystemInstallReconcileOutcome.STILL_PENDING,
                    targetVersionName = targetVersionName,
                    targetVersionCode = targetVersionCode,
                    installedVersionName = installed?.versionName,
                    installedVersionCode = installed?.versionCode,
                    reason = "system version does not prove the install was cancelled",
                )
            }
        }
    }

    private suspend fun settlePendingRow(
        app: InstalledApp,
        resolution: PendingInstallResolution.Reached,
        entry: OrchestratedDownload?,
    ): Boolean {
        try {
            installedAppsRepository.settleInstallFromEvent(
                packageName = app.packageName,
                tag = resolution.resolvedTag,
                versionName = resolution.versionName,
                versionCode = resolution.versionCode,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: failed to settle pending row for ${app.packageName}" }
            return false
        }
        try {
            val disposal = installedAppsRepository.discardParkedInstall(app.packageName, app.pendingInstallFilePath)
            if (disposal == zed.rainxch.core.domain.model.installation.ParkedInstallDisposal.Retained) {
                Logger.w { "Orchestrator: parked install not fully discarded for ${app.packageName}" }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: failed to discard parked file for ${app.packageName}" }
        }
        entry?.filePath?.let { path ->
            try {
                File(path).takeIf { it.exists() }?.delete()
            } catch (e: Exception) {
                Logger.w(e) { "Orchestrator: could not delete parked file $path after settlement" }
            }
        }
        clearPendingNotification(app.packageName)
        systemInstallSerializer.releasePending(app.packageName)
        finishMemorySettlement(app.packageName, entry)
        return true
    }

    private suspend fun rollbackPendingRow(
        app: InstalledApp,
        entry: OrchestratedDownload?,
    ): Boolean {
        val parkedRow =
            app.copy(
                pendingInstallStartedAt = null,
                pendingInstallFilePath = app.pendingInstallFilePath ?: entry?.filePath,
                pendingInstallVersion = app.pendingInstallVersion ?: entry?.releaseTag,
                pendingInstallAssetName = app.pendingInstallAssetName ?: entry?.assetName,
            )
        return try {
            installedAppsRepository.updateApp(parkedRow)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: failed to roll back pending row for ${app.packageName}" }
            false
        }
    }

    private fun isDefinitelyUnreached(
        app: InstalledApp,
        installed: SystemPackageInfo?,
    ): Boolean {
        if (installed == null || !installed.isInstalled) return true
        val targetCode = app.pendingInstallVersionCode ?: app.latestVersionCode ?: 0L
        if (targetCode > 0L) return installed.versionCode < targetCode
        val parkedTag = app.pendingInstallVersion ?: app.latestVersion ?: return false
        if (
            VersionMath.isTimestampTrackedTag(parkedTag) ||
            VersionMath.detectScheme(parkedTag) == VersionMath.Scheme.Unknown
        ) {
            return false
        }
        if (installed.versionName.isBlank() || installed.versionName == SystemPackageInfo.UNKNOWN_VERSION_NAME) {
            return false
        }
        return true
    }

    private fun memoryEntryTargetVerdict(
        entry: OrchestratedDownload,
        installed: SystemPackageInfo?,
    ): Boolean? {
        if (installed == null || !installed.isInstalled) return false
        val targetTag = entry.releaseTag.trim()
        if (targetTag.isEmpty()) return null
        if (
            VersionMath.isSameVersion(targetTag, installed.versionName) ||
            VersionMath.isExactSameVersion(targetTag, installed.versionName)
        ) {
            return true
        }
        if (
            VersionMath.isTimestampTrackedTag(targetTag) ||
            VersionMath.detectScheme(targetTag) == VersionMath.Scheme.Unknown ||
            installed.versionName.isBlank() ||
            installed.versionName == SystemPackageInfo.UNKNOWN_VERSION_NAME
        ) {
            return null
        }
        return false
    }

    private suspend fun finishMemorySettlement(
        packageName: String,
        entry: OrchestratedDownload?,
    ) {
        if (entry == null) return
        updateEntry(packageName) { current ->
            if (
                current.stage == DownloadStage.Completed &&
                current.installOutcome == InstallOutcome.COMPLETED
            ) {
                current
            } else {
                current.copy(stage = DownloadStage.Completed, installOutcome = InstallOutcome.COMPLETED)
            }
        }
    }

    private suspend fun finishMemorySettlementOnly(
        packageName: String,
        entry: OrchestratedDownload,
    ) {
        clearPendingNotification(packageName)
        systemInstallSerializer.releasePending(packageName)
        entry.filePath?.let { path ->
            try {
                File(path).takeIf { it.exists() }?.delete()
            } catch (e: Exception) {
                Logger.w(e) { "Orchestrator: could not delete parked file $path after settlement" }
            }
        }
        finishMemorySettlement(packageName, entry)
    }

    private suspend fun finishMemoryRollback(
        packageName: String,
        entry: OrchestratedDownload?,
        memoryCandidate: Boolean,
    ) {
        systemInstallSerializer.releasePending(packageName)
        if (entry == null || !memoryCandidate) return
        updateEntry(packageName) { current ->
            if (
                current.stage == DownloadStage.Installing ||
                current.installOutcome == InstallOutcome.DELEGATED_TO_SYSTEM
            ) {
                current.copy(stage = DownloadStage.AwaitingInstall, installOutcome = null)
            } else {
                current
            }
        }
    }

    private suspend fun clearPendingNotification(packageName: String) {
        try {
            pendingInstallNotifier.clearPending(packageName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: failed to clear pending notification for $packageName" }
        }
    }

    override suspend fun installPending(packageName: String): InstallOutcome? {
        val entry =
            _downloads.value[packageName]
                ?: run {
                    val app =
                        try {
                            installedAppsRepository.getAppByPackage(packageName)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Logger.e(e) { "Orchestrator: getAppByPackage failed" }
                            null
                        }
                    val filePath = app?.pendingInstallFilePath ?: return null
                    val ext = filePath.substringAfterLast('.', "").lowercase()
                    return runStandaloneInstall(packageName, filePath, ext)
                }

        val filePath = entry.filePath ?: return null
        val ext = entry.assetName.substringAfterLast('.', "").lowercase()
        return runStandaloneInstall(packageName, filePath, ext, entry)
    }

    // The APK is about to be handed to the installer: start the settle window from here,
    // not from a download that may have been deferred for days.
    private suspend fun markInstallHandoff(packageName: String) {
        try {
            installedAppsRepository.recordInstallHandoff(packageName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: failed to record the install hand-off for $packageName" }
        }
    }

    private suspend fun runStandaloneInstall(
        packageName: String,
        filePath: String,
        ext: String,
        entry: OrchestratedDownload? = null,
    ): InstallOutcome? {
        val entryId = _downloads.value[packageName]?.id
        inFlightInstalls += packageName
        updateEntry(packageName) { it.copy(stage = DownloadStage.Installing) }
        var delegated = false
        return try {
            installer.ensurePermissionsOrThrow(ext)
            systemInstallSerializer.awaitFreeAndMarkPending(packageName, timeoutMs = 0L)
            markInstallHandoff(packageName)
            val outcome = installer.install(filePath, ext)
            delegated = outcome == InstallOutcome.DELEGATED_TO_SYSTEM
            adoptUntrackedDownload(entry, filePath, outcome)
            when (outcome) {
                InstallOutcome.COMPLETED -> {
                    systemInstallSerializer.markCompleted(packageName)
                    try {
                        installedAppsRepository.setPendingInstallFilePath(packageName, null)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logger.w(e) { "Orchestrator: failed to clear pending install path post-install" }
                    }
                    pendingInstallNotifier.clearPending(packageName)
                    if (entryId != null) {
                        updateEntry(packageName, onlyId = entryId) { it.copy(stage = DownloadStage.Completed) }
                    }
                }

                InstallOutcome.DELEGATED_TO_SYSTEM -> {
                    if (entryId != null) {
                        updateEntry(packageName, onlyId = entryId) {
                            it.copy(stage = DownloadStage.Completed, installOutcome = outcome)
                        }
                    }
                }
            }
            outcome
        } catch (e: CancellationException) {
            if (!delegated) systemInstallSerializer.markCompleted(packageName)
            throw e
        } catch (t: Throwable) {
            if (!delegated) systemInstallSerializer.markCompleted(packageName)
            Logger.e(t) { "Orchestrator: standalone install failed for $packageName" }
            if (entryId != null) markFailed(packageName, t.message, onlyId = entryId)
            null
        } finally {
            inFlightInstalls -= packageName
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    private suspend fun adoptUntrackedDownload(
        entry: OrchestratedDownload?,
        filePath: String,
        outcome: InstallOutcome,
    ) {
        if (entry == null) return
        try {
            val repoId = entry.repoId ?: return
            val apkInfo =
                try {
                    installer.getApkInfoExtractor().extractPackageInfo(filePath)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w(e) { "Orchestrator: could not read ${entry.assetName} for adoption" }
                    null
                } ?: return
            val packageName = apkInfo.packageName
            if (installedAppsRepository.getAppByPackage(packageName) != null) return
            val isPending = outcome != InstallOutcome.COMPLETED
            val now = Clock.System.now().toEpochMilliseconds()
            installedAppsRepository.saveInstalledApp(
                InstalledApp(
                    packageName = packageName,
                    repoId = repoId,
                    repoName = entry.repoName,
                    repoOwner = entry.repoOwner,
                    repoOwnerAvatarUrl = entry.repoOwnerAvatarUrl ?: "",
                    repoDescription = entry.repoDescription,
                    primaryLanguage = null,
                    repoUrl = "https://${entry.sourceHost ?: "github.com"}/${entry.repoOwner}/${entry.repoName}",
                    // A pending hand-off has not installed anything yet: keep the target in the
                    // pending fields and leave the installed identity unset until the system
                    // proves the package landed.
                    installedVersion = if (isPending) "" else entry.releaseTag,
                    installedAssetName = entry.assetName.takeUnless { isPending },
                    installedAssetUrl = entry.downloadUrl.takeUnless { isPending },
                    latestVersion = null,
                    latestAssetName = null,
                    latestAssetUrl = null,
                    latestAssetSize = null,
                    appName = entry.displayAppName,
                    installSource = InstallSource.THIS_APP,
                    installedAt = now,
                    lastCheckedAt = now,
                    lastUpdatedAt = now,
                    isUpdateAvailable = false,
                    signingFingerprint = apkInfo.signingFingerprint,
                    releaseNotes = "",
                    systemArchitecture = installer.detectSystemArchitecture().name,
                    fileExtension = entry.assetName.substringAfterLast('.', ""),
                    isPendingInstall = isPending,
                    installedVersionName = apkInfo.versionName.takeUnless { isPending },
                    installedVersionCode = if (isPending) 0L else apkInfo.versionCode,
                    installedReleaseId = entry.releaseId.takeUnless { isPending },
                    installedAssetId = entry.assetId.takeIf { !isPending && it > 0L },
                    installedAssetDigest = entry.assetDigest.takeUnless { isPending },
                    boundAt = now.takeUnless { isPending },
                    pendingInstallFilePath = filePath.takeIf { isPending },
                    pendingInstallVersion = entry.releaseTag.takeIf { isPending },
                    pendingInstallAssetName = entry.assetName.takeIf { isPending },
                    pendingInstallReleaseId = entry.releaseId.takeIf { isPending },
                    pendingInstallAssetId = entry.assetId.takeIf { isPending && it > 0L },
                    pendingInstallAssetDigest = entry.assetDigest.takeIf { isPending },
                    pendingInstallStartedAt = now.takeIf { isPending },
                    pendingInstallVersionCode = apkInfo.versionCode.takeIf { isPending },
                    sourceHost = entry.sourceHost,
                ),
            )
            Logger.i { "Orchestrator: adopted $packageName into the library (pending=$isPending)" }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Logger.w(t) { "Orchestrator: failed to adopt ${entry.packageName}" }
        }
    }

    override fun dismiss(packageName: String) {
        _downloads.update { it - packageName }
    }

    private suspend fun updateEntry(
        packageName: String,
        onlyId: String? = null,
        transform: (OrchestratedDownload) -> OrchestratedDownload,
    ) {
        stateMutex.withLock {
            _downloads.update { state ->
                val current = state[packageName] ?: return@update state
                if (onlyId != null && current.id != onlyId) return@update state
                state + (packageName to transform(current))
            }
        }
    }

    private suspend fun markFailed(
        packageName: String,
        message: String?,
        onlyId: String? = null,
    ) {
        stateMutex.withLock {
            _downloads.update { state ->
                val current = state[packageName] ?: return@update state
                if (onlyId != null && current.id != onlyId) return@update state
                state + (packageName to current.copy(stage = DownloadStage.Failed, errorMessage = message))
            }
        }
    }

    private fun generateId(): String = Random.nextLong().toULong().toString(36) + Random.nextLong().toULong().toString(36)
}

private val InstallPolicy.priority: Int
    get() =
        when (this) {
            InstallPolicy.ExternalHandoff -> -1
            InstallPolicy.DeferUntilUserAction -> 0
            InstallPolicy.InstallWhileForeground -> 1
            InstallPolicy.AlwaysInstall -> 2
        }
