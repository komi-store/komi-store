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
import zed.rainxch.core.data.download.AssetRefetchOutcome
import zed.rainxch.core.data.download.AssetSourceGoneException
import zed.rainxch.core.data.download.AssetSourceRefetcher
import zed.rainxch.core.data.download.DownloadAttemptSnapshot
import zed.rainxch.core.data.download.DownloadDiagnostics
import zed.rainxch.core.data.download.DownloadFailureException
import zed.rainxch.core.data.download.DownloadFailureKind
import zed.rainxch.core.data.download.FilesInUse
import zed.rainxch.core.data.network.GithubAssetAuth
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.installation.ApkInstallDecision
import zed.rainxch.core.domain.model.installation.ApkInstallGate
import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.installation.DownloadedArtifact
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.PendingInstallResolution
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.installation.confirmInstall
import zed.rainxch.core.domain.model.installation.hasPendingIdentity
import zed.rainxch.core.domain.model.installation.isReallyInstalled
import zed.rainxch.core.domain.model.installation.mismatchWith
import zed.rainxch.core.domain.model.installation.pendingInstallResolution
import zed.rainxch.core.domain.model.installation.stageDownloadedArtifact
import zed.rainxch.core.domain.model.installation.stageInstall
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.DownloadTargetResolver
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.repository.settlePendingInstall
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.DownloadStagePhase
import zed.rainxch.core.domain.system.InstallFailureReason
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.MultiSourceDownloader
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.PendingInstallNotice
import zed.rainxch.core.domain.system.PendingInstallNotifier
import zed.rainxch.core.domain.system.SystemInstallReconcileItem
import zed.rainxch.core.domain.system.SystemInstallReconcileOutcome
import zed.rainxch.core.domain.system.SystemInstallReconcileResult
import zed.rainxch.core.domain.system.SystemInstallReconciler
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.system.installFailureReason
import zed.rainxch.core.domain.system.phase
import zed.rainxch.core.domain.utils.AssetFileName
import zed.rainxch.core.domain.utils.AssetVariant
import zed.rainxch.core.domain.utils.VersionMath
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.uuid.Uuid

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
    private val filesInUse: FilesInUse? = null,
    private val tweaksRepository: TweaksRepository? = null,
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

    // The result can come long after the entry was dismissed, or in a new process, so the row's
    // waiting file stands in for a missing entry.
    override suspend fun reportInstallFailure(
        packageName: String,
        reason: InstallFailureReason,
        detail: String?,
    ) {
        val row = returnToWaiting(packageName)
        stateMutex.withLock {
            _downloads.update { state ->
                val waiting =
                    state[packageName]
                        ?: state.values.firstOrNull { it.filePath != null && it.filePath == row?.pendingInstallFilePath }
                        ?: row?.toWaitingDownload()
                        ?: return@update state
                val isDownloading =
                    waiting.stage.phase == DownloadStagePhase.Live || waiting.stage == DownloadStage.Paused
                if (isDownloading) return@update state
                state - waiting.packageName + (
                    packageName to
                        waiting.copy(
                            packageName = packageName,
                            stage = DownloadStage.Failed,
                            installOutcome = null,
                            installFailureReason = reason,
                            gateConflict = null,
                            errorMessage = detail,
                        )
                )
            }
        }
    }

    override suspend fun reportInstallCancelled(packageName: String) {
        returnToWaiting(packageName)
        finishMemoryRollback(packageName, _downloads.value[packageName], memoryCandidate = true)
    }

    private suspend fun returnToWaiting(packageName: String): InstalledApp? {
        val row = tryNonCancel { installedAppsRepository.getAppByPackage(packageName) }
        if (row?.pendingInstallStartedAt == null) return row
        val waiting = row.copy(pendingInstallStartedAt = null)
        tryNonCancel { installedAppsRepository.updateApp(waiting) }
        return waiting
    }

    private fun InstalledApp.toWaitingDownload(): OrchestratedDownload? =
        pendingInstallFilePath?.let { path ->
            val isBuildOnOffer = pendingInstallAssetId != null && pendingInstallAssetId == latestAssetId
            OrchestratedDownload(
                id = generateId(),
                packageName = packageName,
                repoOwner = repoOwner,
                repoName = repoName,
                repoId = repoId,
                sourceHost = sourceHost,
                repoOwnerAvatarUrl = repoOwnerAvatarUrl,
                repoDescription = repoDescription,
                displayAppName = appName,
                assetName = pendingInstallAssetName ?: File(path).name,
                assetSize = latestAssetSize?.takeIf { isBuildOnOffer } ?: 0L,
                assetId = pendingInstallAssetId ?: 0L,
                assetDigest = pendingInstallAssetDigest,
                downloadUrl = latestAssetUrl?.takeIf { isBuildOnOffer }.orEmpty(),
                releaseTag = pendingInstallVersion.orEmpty(),
                releaseId = pendingInstallReleaseId,
                releasePublishedAt = pendingInstallReleasePublishedAt,
                filePath = path,
                installPolicy = InstallPolicy.DeferUntilUserAction,
                stage = DownloadStage.AwaitingInstall,
                progressPercent = 100,
            )
        }

    override suspend fun enqueue(spec: DownloadSpec): String {
        val id = generateId()
        val lockedSpec = lockTargetDir(spec)
        val initial = buildInitialEntry(lockedSpec, id)
        var claimedForSweep: Set<String>? = null
        var supersededJob: Job? = null
        val job: Job
        stateMutex.withLock {
            // A save takes over the repository's only entry from an installer that is just waiting.
            val existing =
                _downloads.value[lockedSpec.packageName]?.takeUnless {
                    lockedSpec.installPolicy == InstallPolicy.SaveOnly && it.stage == DownloadStage.AwaitingInstall
                }
            if (existing != null && existing.isActiveStage() && !existing.lostItsFile()) {
                if (existing.isCrossSaveAndInstallInFlight(lockedSpec)) {
                    return existing.id
                }
                if (existing.matchesSpec(lockedSpec)) {
                    promoteInstallPolicyIfNeeded(existing, lockedSpec)
                    return existing.id
                }
                supersededJob = activeJobs.remove(lockedSpec.packageName)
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

        supersededJob?.cancel()
        claimedForSweep?.let(::launchOrphanSweep)
        job.start()
        return id
    }

    private fun promoteInstallPolicyIfNeeded(
        existing: OrchestratedDownload,
        lockedSpec: DownloadSpec,
    ) {
        if (lockedSpec.installPolicy != InstallPolicy.SaveOnly &&
            existing.installPolicy != lockedSpec.installPolicy &&
            existing.installPolicy.priority < lockedSpec.installPolicy.priority
        ) {
            _downloads.update { state ->
                state + (lockedSpec.packageName to existing.copy(installPolicy = lockedSpec.installPolicy))
            }
        }
    }

    private fun OrchestratedDownload.matchesSpec(spec: DownloadSpec): Boolean {
        if (gateConflict != null) return false
        if (releaseTag != spec.releaseTag) return false
        if (assetName != spec.asset.name) return false
        if (downloadUrl != spec.asset.downloadUrl) return false
        if (enforceTargetPackage != spec.enforceTargetPackage) return false
        if (allowDowngrade != spec.allowDowngrade) return false
        if (allowSignerOverride != spec.allowSignerOverride) return false
        if (spec.asset.id > 0L && assetId > 0L && assetId != spec.asset.id) return false
        if (ArtifactDigest.contradicts(assetDigest, spec.asset.digest)) return false
        return true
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
            releasePublishedAt = spec.releasePublishedAt,
            filePath = null,
            installPolicy = spec.installPolicy,
            stage = DownloadStage.Queued,
            progressPercent = null,
            targetDirSnapshot = spec.targetDirSnapshot,
            enforceTargetPackage = spec.enforceTargetPackage,
            allowDowngrade = spec.allowDowngrade,
            allowSignerOverride = spec.allowSignerOverride,
            pickedAssetIndex = spec.pickedAssetIndex,
            siblingAssetCount = spec.siblingAssetCount,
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
                markFailed(spec.packageName, onlyId = id)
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
                val gateDecision = evaluateDownloadedApkGateDecision(verified.spec, verified.filePath)
                if (gateDecision != ApkInstallDecision.Proceed) {
                    handleGateConflict(verified.spec, verified.filePath, id, gateDecision)
                } else if (differsFromTrackedApp(spec.packageName, verified.filePath)) {
                    // Handed back to the screen that asked, and not parked: no row may offer this file.
                    Logger.w {
                        "Orchestrator: ${verified.spec.asset.name} is not the tracked " +
                            "${spec.packageName}, not installing it"
                    }
                    updateEntry(spec.packageName, onlyId = id) { it.copy(stage = DownloadStage.AwaitingInstall) }
                } else {
                    runInstall(verified.spec, verified.filePath, id)
                }
            }

            InstallPolicy.InstallWhileForeground, InstallPolicy.DeferUntilUserAction -> {
                parkForUser(verified.spec, verified.filePath, id)
            }

            InstallPolicy.ExternalHandoff -> {
                filesInUse?.keep(verified.filePath, FilesInUse.HANDED_TO_ANOTHER_INSTALLER)
                updateEntry(spec.packageName, onlyId = id) {
                    it.copy(stage = DownloadStage.AwaitingInstall, filePath = verified.filePath)
                }
            }

            InstallPolicy.SaveOnly -> {
                saveArchive(verified.spec, verified.filePath, id)
            }
        }
    }

    private suspend fun downloadAndVerify(
        spec: DownloadSpec,
        id: String,
    ): VerifiedDownload? {
        val initialScopedName = AssetFileName.scoped(spec.repoOwner, spec.repoName, spec.asset.name)
        updateEntry(spec.packageName, onlyId = id) {
            it.copy(stage = DownloadStage.Downloading, bytesDownloaded = 0L, totalBytes = spec.asset.size.takeIf { s -> s > 0 })
        }

        val effectiveSpec =
            try {
                fetchAsset(spec, initialScopedName, id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(e) { "Orchestrator: download failed for ${spec.packageName}" }
                markFailed(spec.packageName, onlyId = id, failureCode = e.downloadFailureCode(spec))
                return null
            }
        return verifyFetched(spec, effectiveSpec, id)
    }

    private suspend fun verifyFetched(
        spec: DownloadSpec,
        effectiveSpec: DownloadSpec,
        id: String,
    ): VerifiedDownload? {
        val effectiveScopedName = AssetFileName.scoped(effectiveSpec.repoOwner, effectiveSpec.repoName, effectiveSpec.asset.name)
        val filePath =
            (
                effectiveSpec.targetDirSnapshot?.let { downloader.getDownloadedFilePath(effectiveScopedName, it) }
                    ?: downloader.getDownloadedFilePath(effectiveScopedName)
            ) ?: error("Downloaded file missing: $effectiveScopedName")

        updateEntry(spec.packageName, onlyId = id) { it.copy(filePath = filePath, progressPercent = 100) }
        val verified = verifyDigestOrRefetch(spec, effectiveSpec, effectiveScopedName, filePath, id) ?: return null
        val canonicalDigest =
            ArtifactDigest.canonical(verified.spec.asset.digest)
                ?: computeTemporaryDigestSafely(verified.filePath, spec.packageName)
        val finalSpec =
            if (canonicalDigest == verified.spec.asset.digest) {
                verified.spec
            } else {
                verified.spec.copy(asset = verified.spec.asset.copy(digest = canonicalDigest))
            }
        updateEntry(spec.packageName, onlyId = id) {
            it.copy(
                filePath = verified.filePath,
                progressPercent = 100,
                downloadUrl = finalSpec.asset.downloadUrl,
                assetSize = finalSpec.asset.size,
                totalBytes = finalSpec.asset.size.takeIf { size -> size > 0L } ?: it.totalBytes,
                assetId = finalSpec.asset.id,
                assetDigest = finalSpec.asset.digest,
                releaseTag = finalSpec.releaseTag,
                releaseId = finalSpec.releaseId,
                releasePublishedAt = finalSpec.releasePublishedAt,
                isFileReplaced = finalSpec.replacesFileOf(spec),
            )
        }
        return VerifiedDownload(spec = finalSpec, filePath = verified.filePath)
    }

    private suspend fun computeTemporaryDigestSafely(
        filePath: String,
        packageName: String,
    ): String? =
        try {
            ArtifactDigest.canonical(digestVerifier.computeSha256(filePath))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: could not hash temporary download for $packageName" }
            null
        }

    private suspend fun streamProgress(
        packageName: String,
        id: String,
        flow: Flow<DownloadProgress>,
    ) {
        flow.collect { progress ->
            updateEntry(packageName, onlyId = id) { it.withProgress(progress) }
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

    private fun goneAssetFailureCode(
        outcome: AssetRefetchOutcome,
        failure: AssetSourceGoneException,
    ): FailureCode {
        val needsSignIn = (outcome as? AssetRefetchOutcome.Unverifiable)?.failureCode == FailureCode.AuthRequired
        return when {
            outcome == AssetRefetchOutcome.Removed -> FailureCode.AssetExpired
            failure.failureCode == FailureCode.AssetExpired && needsSignIn -> FailureCode.AuthRequired
            else -> failure.failureCode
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
        val outcome = assetSourceRefetcher.refetchOutcome(spec)
        val refetchedRaw = (outcome as? AssetRefetchOutcome.Moved)?.spec ?: resolveTrackedReplacement(spec)
        if (refetchedRaw == null) {
            val code = goneAssetFailureCode(outcome, failure)
            val reported = AssetSourceGoneException(failure.statusCode, failure.message.orEmpty(), code)
            retryViaAuthenticatedAssetApi(reported, spec, scopedName, identity, id)
            return spec
        }
        val refetched = refetchedRaw.copy(targetDirSnapshot = spec.targetDirSnapshot)
        val refetchedScopedName =
            AssetFileName.scoped(refetched.repoOwner, refetched.repoName, refetched.asset.name)
        Logger.w(failure) {
            "Orchestrator: ${spec.asset.name} is no longer at ${spec.releaseTag}; " +
                "the repository now offers it at ${refetched.releaseTag}, retrying"
        }
        updateEntry(spec.packageName, onlyId = id) {
            it.copy(
                bytesDownloaded = 0L,
                progressPercent = 0,
                assetName = refetched.asset.name,
                downloadUrl = refetched.asset.downloadUrl,
                assetSize = refetched.asset.size,
                assetId = refetched.asset.id,
                assetDigest = refetched.asset.digest,
                releaseTag = refetched.releaseTag,
                releaseId = refetched.releaseId,
                releasePublishedAt = refetched.releasePublishedAt,
                isFileReplaced = refetched.replacesFileOf(spec),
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
                    multiSourceDownloader.download(refetched.asset.downloadUrl, refetchedScopedName, refetchedIdentity, it)
                } ?: multiSourceDownloader.download(
                    refetched.asset.downloadUrl,
                    refetchedScopedName,
                    identity = refetchedIdentity,
                )
            streamProgress(spec.packageName, id, flow)
        } catch (retry: CancellationException) {
            throw retry
        } catch (retry: Exception) {
            retryViaAuthenticatedAssetApi(retry, refetched, refetchedScopedName, refetchedIdentity, id)
        }
        return refetched
    }

    private suspend fun verifyDigestOrRefetch(
        spec: DownloadSpec,
        effectiveSpec: DownloadSpec,
        scopedName: String,
        initialFilePath: String,
        id: String,
    ): VerifiedDownload? {
        val expectedDigest = ArtifactDigest.canonical(effectiveSpec.asset.digest)
        val mismatch =
            if (expectedDigest != null) {
                digestVerifier.verify(initialFilePath, expectedDigest)
            } else {
                Logger.i { "No digest for ${effectiveSpec.asset.name}, skipping SHA-256 verification" }
                null
            }
        return if (mismatch == null) {
            VerifiedDownload(spec = effectiveSpec, filePath = initialFilePath)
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
        val _ = runCatching { java.io.File(failedFilePath).delete() }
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
    ): VerifiedDownload? {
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
        markFailed(spec.packageName, onlyId = id, failureCode = FailureCode.MirrorFailed)
        return null
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    private suspend fun refetchAfterDigestMismatch(
        spec: DownloadSpec,
        effectiveSpec: DownloadSpec,
        scopedName: String,
        failedFilePath: String,
        id: String,
    ): VerifiedDownload? {
        val refetchOutcome =
            try {
                assetSourceRefetcher.refetchOutcome(effectiveSpec)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(e) { "Orchestrator: asset metadata refetch failed for ${spec.asset.name}" }
                AssetRefetchOutcome.Unverifiable(FailureCode.NetworkUnreachable, e.message)
            }
        val targetSpec =
            when (refetchOutcome) {
                is AssetRefetchOutcome.Moved -> {
                    val movedSpec = refetchOutcome.spec.copy(targetDirSnapshot = effectiveSpec.targetDirSnapshot)
                    val movedDigest = ArtifactDigest.canonical(movedSpec.asset.digest)
                    if (movedDigest != null && digestVerifier.verify(failedFilePath, movedDigest) == null) {
                        return VerifiedDownload(spec = movedSpec, filePath = failedFilePath)
                    }
                    movedSpec
                }

                AssetRefetchOutcome.Unchanged,
                AssetRefetchOutcome.Removed,
                is AssetRefetchOutcome.Unverifiable,
                -> {
                    effectiveSpec
                }
            }
        discardCorruptDownload(failedFilePath, scopedName, targetSpec.targetDirSnapshot)
        if (!ProxyManager.isDirectAllowed(TrafficKind.RELEASE_ASSET)) {
            return failDisallowedDirectDigestMismatch(spec, targetSpec, scopedName, id)
        }
        updateEntry(spec.packageName, onlyId = id) {
            it.copy(
                progressPercent = 0,
                bytesDownloaded = 0L,
                downloadUrl = targetSpec.asset.downloadUrl,
                assetSize = targetSpec.asset.size,
                totalBytes = targetSpec.asset.size.takeIf { size -> size > 0L } ?: it.totalBytes,
                assetId = targetSpec.asset.id,
                assetDigest = targetSpec.asset.digest,
                releaseTag = targetSpec.releaseTag,
                releaseId = targetSpec.releaseId,
                releasePublishedAt = targetSpec.releasePublishedAt,
            )
        }
        val sourceUrl = authenticatedGithubAssetUrl(targetSpec) ?: targetSpec.asset.downloadUrl
        val identity =
            AssetIdentity(
                assetId = targetSpec.asset.id,
                digest = targetSpec.asset.digest,
                size = targetSpec.asset.size,
            )
        try {
            val flow =
                targetSpec.targetDirSnapshot?.let { downloader.download(sourceUrl, scopedName, true, identity, it) }
                    ?: downloader.download(sourceUrl, scopedName, bypassMirror = true, identity = identity)
            streamProgress(spec.packageName, id, flow)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Logger.e(t) { "Orchestrator: source re-fetch failed for ${spec.asset.name}" }
            markFailed(spec.packageName, onlyId = id, failureCode = t.downloadFailureCode(targetSpec))
            return null
        }
        val refetchedPath =
            (
                targetSpec.targetDirSnapshot?.let { downloader.getDownloadedFilePath(scopedName, it) }
                    ?: downloader.getDownloadedFilePath(scopedName)
            ) ?: error("Downloaded file missing after re-fetch: $scopedName")
        val stillMismatched =
            ArtifactDigest.canonical(targetSpec.asset.digest)?.let { digestVerifier.verify(refetchedPath, it) }
        return if (stillMismatched != null) {
            Logger.w {
                "Orchestrator: digest still mismatched after the source re-fetch for " +
                    "${spec.asset.name}: $stillMismatched"
            }
            val _ = runCatching { java.io.File(refetchedPath).delete() }
            markFailed(spec.packageName, onlyId = id, failureCode = FailureCode.ChecksumMismatch)
            null
        } else {
            updateEntry(spec.packageName, onlyId = id) {
                it.copy(filePath = refetchedPath, progressPercent = 100)
            }
            VerifiedDownload(spec = targetSpec, filePath = refetchedPath)
        }
    }

    private suspend fun saveArchive(
        spec: DownloadSpec,
        filePath: String,
        id: String,
    ) {
        // Pausing during a slow move to another drive would leave a finished file marked as paused.
        withContext(NonCancellable) {
            val savedPath = downloader.moveToArchivesDir(filePath, spec.asset.name)
            updateEntry(spec.packageName, onlyId = id) {
                it.copy(filePath = savedPath, stage = DownloadStage.Completed)
            }
        }
    }

    private suspend fun differsFromTrackedApp(
        packageName: String,
        filePath: String,
    ): Boolean {
        val tracked = installedAppsRepository.getAppByPackage(packageName) ?: return false
        val apkInfo = installer.getApkInfoExtractor().extractPackageInfo(filePath)
        return apkInfo != null && tracked.mismatchWith(apkInfo) != null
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
        val slotKey = installSlotKey(spec.packageName, filePath)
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
            val handoffStartedAt = Clock.System.now().toEpochMilliseconds()
            parkedTarget = parkTargetIdentity(spec, filePath, handoffStartedAt)
            systemInstallSerializer.awaitFreeAndMarkPending(slotKey)
            val outcome = installer.install(filePath, ext)
            delegated = outcome == InstallOutcome.DELEGATED_TO_SYSTEM
            if (!delegated) systemInstallSerializer.markCompleted(slotKey)
            adoptUntrackedDownload(_downloads.value[spec.packageName], filePath, outcome, handoffStartedAt)
            settleCompletedInstall(spec.packageName, filePath, id, outcome)
        } catch (e: CancellationException) {
            if (!delegated) systemInstallSerializer.markCompleted(slotKey)
            throw e
        } catch (t: Throwable) {
            if (!delegated) systemInstallSerializer.markCompleted(slotKey)
            if (parkedTarget) {
                runCatching { installedAppsRepository.updatePendingStatus(spec.packageName, false) }
                    .onFailure { Logger.w(it) { "Orchestrator: failed to clear pending for ${spec.packageName}" } }
            }
            Logger.e(t) { "Orchestrator: install failed for ${spec.packageName}" }
            markFailed(spec.packageName, onlyId = id, reason = t.installFailureReason)
        } finally {
            inFlightInstalls -= spec.packageName
        }
    }

    // An untracked app is keyed by its repository, but the system reports results by package.
    private suspend fun installSlotKey(
        packageName: String,
        filePath: String,
    ): String =
        if (packageName.contains('/')) {
            extractApkInfoOrNull(filePath, packageName)?.packageName ?: packageName
        } else {
            packageName
        }

    // Only callers that pass a release hand the install record to the orchestrator; Details writes its own.
    private suspend fun parkTargetIdentity(
        spec: DownloadSpec,
        filePath: String,
        startedAt: Long,
    ): Boolean =
        try {
            val app = installedAppsRepository.getAppByPackage(spec.packageName)
            val apkInfo = app?.let { installer.getApkInfoExtractor().extractPackageInfo(filePath) }
            if (app == null || apkInfo == null || apkInfo.packageName != spec.packageName) {
                false
            } else {
                val previousParkedPath = app.pendingInstallFilePath
                installedAppsRepository.updateApp(buildParkedInstallApp(app, spec, apkInfo, filePath, startedAt))
                deleteSupersededParkedFile(previousParkedPath, filePath)
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: could not park install target for ${spec.packageName}" }
            false
        }

    private suspend fun evaluateDownloadedApkGateDecision(
        spec: DownloadSpec,
        filePath: String,
    ): ApkInstallDecision {
        val apkInfo = extractApkInfoOrNull(filePath, spec.packageName) ?: return ApkInstallDecision.Proceed
        val targetPkg =
            if (spec.enforceTargetPackage) {
                spec.packageName
            } else {
                apkInfo.packageName.takeIf { it.isNotBlank() } ?: spec.packageName
            }
        val existingTarget = resolveEffectiveGateTarget(targetPkg)
        return ApkInstallGate.evaluate(
            expectedPackageName = spec.packageName.takeIf { spec.enforceTargetPackage },
            existingTarget = existingTarget,
            apkInfo = apkInfo,
            allowDowngrade = spec.allowDowngrade,
            allowSignerOverride = spec.allowSignerOverride,
        )
    }

    private suspend fun resolveEffectiveGateTarget(packageName: String): InstalledApp? =
        installedAppsRepository.getAppByPackage(packageName)

    private fun buildParkedInstallApp(
        app: zed.rainxch.core.domain.model.installation.InstalledApp,
        spec: DownloadSpec,
        apkInfo: zed.rainxch.core.domain.model.apk.ApkPackageInfo,
        filePath: String,
        startedAt: Long,
    ): zed.rainxch.core.domain.model.installation.InstalledApp =
        app.stageDownloadedArtifact(
            DownloadedArtifact(
                filePath = filePath,
                releaseTag = spec.releaseTag,
                releaseId = spec.releaseId,
                assetId = spec.asset.id.takeIf { it > 0L },
                assetName = spec.asset.name,
                assetUrl = spec.asset.downloadUrl,
                assetSize = spec.asset.size.takeIf { it > 0L },
                assetDigest = spec.asset.digest,
                releasePublishedAt = spec.releasePublishedAt,
                versionName = apkInfo.versionName,
                versionCode = apkInfo.versionCode,
                startedAt = startedAt,
            ),
        )

    private suspend fun parkForUser(
        spec: DownloadSpec,
        filePath: String,
        id: String,
    ) {
        val gateDecision = evaluateDownloadedApkGateDecision(spec, filePath)
        if (gateDecision != ApkInstallDecision.Proceed) {
            handleGateConflict(spec, filePath, id, gateDecision)
            return
        }
        val existingRow = tryNonCancel { installedAppsRepository.getAppByPackage(spec.packageName) }
        val ownRow = existingRow?.takeUnless { isFileOfAnotherApp(it, filePath) }
        val isStaged = (existingRow != null && ownRow == null) || stageForUser(spec, filePath, ownRow)
        if (!isStaged) {
            // Do not announce a park that the DB does not know about: without the path the row
            // can never be settled and the user sees a pending install that cannot finish.
            markFailed(spec.packageName, onlyId = id)
            return
        }
        if (ownRow == null) filesInUse?.keep(filePath, FilesInUse.READY_TO_INSTALL)
        // The page can be left while the file is checked, so who installs it is decided only now.
        val deferred =
            stateMutex.withLock {
                val current = _downloads.value[spec.packageName]?.takeIf { it.id == id }
                if (current != null && current.installPolicy != InstallPolicy.DeferUntilUserAction) {
                    _downloads.update { it + (spec.packageName to current.copy(stage = DownloadStage.AwaitingInstall)) }
                }
                current?.takeIf { it.installPolicy == InstallPolicy.DeferUntilUserAction }
            }
        deferred?.let { offerForInstall(it) }
    }

    private suspend fun stageForUser(
        spec: DownloadSpec,
        filePath: String,
        existingRow: InstalledApp?,
    ): Boolean {
        val downloadedDigest =
            ArtifactDigest.canonical(spec.asset.digest)
                ?: computeTemporaryDigestSafely(filePath, spec.packageName)
        val previousParkedPath = existingRow?.pendingInstallFilePath
        val releasePublishedAt =
            spec.releasePublishedAt
                ?: existingRow
                    ?.takeIf { spec.releaseId != null && it.latestReleaseId == spec.releaseId }
                    ?.latestReleasePublishedAt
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
            return false
        }
        deleteSupersededParkedFile(previousParkedPath, filePath)
        return true
    }

    // A repository can ship several apps, and the file of another one must not replace what this row waits with.
    private suspend fun isFileOfAnotherApp(
        row: InstalledApp,
        filePath: String,
    ): Boolean {
        val filePackage = extractApkInfoOrNull(filePath, row.packageName)?.packageName
        return filePackage != null && filePackage != row.packageName
    }

    // The Library offers waiting files from its rows. A new app has none yet, so it gets one here:
    // the entry alone would look like a running download and be gone after a restart.
    private suspend fun offerForInstall(waiting: OrchestratedDownload) {
        val filePath = waiting.filePath ?: return
        val row = tryNonCancel { installedAppsRepository.getAppByPackage(waiting.packageName) }
        val hasRow = row != null && !isFileOfAnotherApp(row, filePath)
        val savedPackage =
            if (hasRow) null else adoptUntrackedDownload(waiting, filePath, outcome = null, handoffStartedAt = null)
        pendingInstallNotifier.notifyPending(
            PendingInstallNotice(
                packageName = savedPackage ?: waiting.packageName,
                repoOwner = waiting.repoOwner,
                repoName = waiting.repoName,
                sourceHost = waiting.sourceHost,
                appName = waiting.displayAppName,
                versionTag = waiting.releaseTag,
            ),
        )
        if (savedPackage != null) filesInUse?.release(filePath)
        stateMutex.withLock {
            _downloads.update { state ->
                val current = state[waiting.packageName]?.takeIf { it.id == waiting.id } ?: return@update state
                if (savedPackage != null && current.installPolicy == InstallPolicy.DeferUntilUserAction) {
                    state - waiting.packageName
                } else {
                    state + (waiting.packageName to current.copy(stage = DownloadStage.AwaitingInstall))
                }
            }
        }
    }

    private suspend fun handleGateConflict(
        spec: DownloadSpec,
        filePath: String,
        id: String,
        gateDecision: ApkInstallDecision,
    ) {
        val currentPolicy =
            stateMutex.withLock {
                val current = _downloads.value[spec.packageName]
                if (current != null && current.id != id) return
                current?.installPolicy ?: spec.installPolicy
            }
        val hasWaitingScreen =
            currentPolicy == InstallPolicy.InstallWhileForeground || currentPolicy == InstallPolicy.AlwaysInstall
        if (hasWaitingScreen) {
            Logger.w {
                "Orchestrator: holding gate conflict ($gateDecision) for ${spec.packageName} without parking"
            }
            updateEntry(spec.packageName, onlyId = id) {
                it.copy(
                    stage = DownloadStage.AwaitingInstall,
                    filePath = filePath,
                    gateConflict = gateDecision,
                )
            }
            return
        }
        Logger.w { "Orchestrator: blocking park for ${spec.packageName}: $gateDecision" }
        deleteParkedFile(filePath)
        markFailed(spec.packageName, onlyId = id, gateConflict = gateDecision)
    }

    private fun deleteSupersededParkedFile(
        previousPath: String?,
        newPath: String,
    ) {
        if (previousPath.isNullOrBlank()) return
        val previousCanonical = runCatching { File(previousPath).canonicalPath }.getOrElse { previousPath }
        val newCanonical = runCatching { File(newPath).canonicalPath }.getOrElse { newPath }
        if (previousCanonical != newCanonical) {
            deleteParkedFile(previousPath)
        }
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

    override suspend fun downgradeToDeferred(packageName: String) {
        var externalHandoffToPark: ExternalHandoffParkData? = null
        var waiting: OrchestratedDownload? = null
        var conflictFileToDrop: String? = null
        stateMutex.withLock {
            val existing =
                _downloads.value[packageName]?.takeUnless {
                    it.installPolicy == InstallPolicy.SaveOnly
                } ?: return
            val deferred = existing.copy(installPolicy = InstallPolicy.DeferUntilUserAction)
            when (existing.stage) {
                DownloadStage.Queued, DownloadStage.Downloading, DownloadStage.Paused -> {
                    _downloads.update { it + (packageName to deferred) }
                }

                DownloadStage.AwaitingInstall -> {
                    if (existing.gateConflict != null) {
                        _downloads.update { it + (packageName to deferred.copy(stage = DownloadStage.Failed)) }
                        conflictFileToDrop = existing.filePath
                    } else {
                        _downloads.update { it + (packageName to deferred) }
                        val readyFilePath = existing.filePath
                        if (existing.installPolicy == InstallPolicy.ExternalHandoff && readyFilePath != null) {
                            externalHandoffToPark =
                                ExternalHandoffParkData(
                                    spec = existing.toDeferredDownloadSpec(),
                                    filePath = readyFilePath,
                                    id = existing.id,
                                )
                        } else if (existing.installPolicy == InstallPolicy.InstallWhileForeground) {
                            waiting = deferred
                        }
                    }
                }

                DownloadStage.Installing,
                DownloadStage.Completed,
                DownloadStage.Cancelled,
                DownloadStage.Failed,
                -> {
                    Unit
                }
            }
        }
        if (conflictFileToDrop != null) {
            deleteParkedFile(conflictFileToDrop)
            return
        }
        val parkData = externalHandoffToPark
        if (parkData != null) {
            parkForUser(
                spec = parkData.spec,
                filePath = parkData.filePath,
                id = parkData.id,
            )
            return
        }
        waiting?.let { offerForInstall(it) }
    }

    private fun OrchestratedDownload.toDeferredDownloadSpec(): DownloadSpec =
        DownloadSpec(
            packageName = packageName,
            repoOwner = repoOwner,
            repoName = repoName,
            repoId = repoId,
            sourceHost = sourceHost,
            repoOwnerAvatarUrl = repoOwnerAvatarUrl,
            repoDescription = repoDescription,
            asset =
                GithubAsset(
                    id = assetId,
                    name = assetName,
                    contentType = "",
                    size = assetSize,
                    downloadUrl = downloadUrl,
                    digest = assetDigest,
                ),
            displayAppName = displayAppName,
            installPolicy = InstallPolicy.DeferUntilUserAction,
            releaseTag = releaseTag,
            releaseId = releaseId,
            releasePublishedAt = releasePublishedAt,
            targetDirSnapshot = targetDirSnapshot,
            enforceTargetPackage = enforceTargetPackage,
            allowDowngrade = allowDowngrade,
            allowSignerOverride = allowSignerOverride,
            pickedAssetIndex = pickedAssetIndex,
            siblingAssetCount = siblingAssetCount,
        )

    private data class ExternalHandoffParkData(
        val spec: DownloadSpec,
        val filePath: String,
        val id: String,
    )

    override suspend fun cancel(packageName: String) {
        val job = stateMutex.withLock { activeJobs.remove(packageName) }
        // The job cuts its own request. A cancel by file name would also end another download that waits for the same file.
        job?.cancel()

        val entry = _downloads.value[packageName]
        if (entry?.stage == DownloadStage.AwaitingInstall) {
            filesInUse?.release(entry.filePath.orEmpty())
            if (ownsPendingRecord(entry)) {
                // Cancelling the park must drop the parked identity and its start time too:
                // a leftover would be adopted by the next unrelated install.
                clearPendingRecordOnDiscard(packageName)
            }
        }

        job?.join()

        stateMutex.withLock {
            _downloads.update { state ->
                // A saved archive stays until the screen has told the user where it went.
                val current = state[packageName]?.takeUnless { it.isSavedArchive } ?: return@update state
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
                releasePublishedAt = entry.releasePublishedAt,
                targetDirSnapshot = entry.targetDirSnapshot,
                enforceTargetPackage = entry.enforceTargetPackage,
                allowDowngrade = entry.allowDowngrade,
                allowSignerOverride = entry.allowSignerOverride,
                pickedAssetIndex = entry.pickedAssetIndex,
                siblingAssetCount = entry.siblingAssetCount,
            )
        enqueue(spec)
    }

    override suspend fun discard(packageName: String) {
        val entry = _downloads.value[packageName]
        cancel(packageName)
        stateMutex.withLock {
            _downloads.update { it - packageName }
        }
        // The background worker announces a waiting file without an entry here.
        if (entry == null) clearPendingNotification(packageName)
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
            if (entry.stage == DownloadStage.Failed && ownsPendingRecord(entry)) {
                clearPendingRecordOnDiscard(packageName)
            }
        }
    }

    // A download that failed or was refused never replaced an older file that still waits in the row.
    private suspend fun ownsPendingRecord(entry: OrchestratedDownload): Boolean {
        val waitingPath = tryNonCancel { installedAppsRepository.getAppByPackage(entry.packageName) }?.pendingInstallFilePath
        return waitingPath == null || waitingPath == entry.filePath
    }

    // cancel() only clears the pending record of a park that reached AwaitingInstall, so a park
    // that failed on its way there would keep an identity and a path no install can settle.
    private suspend fun clearPendingRecordOnDiscard(packageName: String) {
        clearPendingIdentityOnDiscard(packageName)
        clearPendingPathOnDiscard(packageName)
        clearPendingNotification(packageName)
    }

    private fun deleteParkedFile(path: String?) {
        if (path == null) return
        try {
            File(path).takeIf { it.exists() }?.delete()
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: could not delete parked file $path" }
        }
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

    @Suppress("LongMethod", "CyclomaticComplexMethod", "ReturnCount")
    override suspend fun reconcilePendingSystemInstalls(): SystemInstallReconcileResult =
        reconcileMutex.withLock {
            val allApps =
                tryNonCancel {
                    installedAppsRepository
                        .getAllInstalledApps()
                        .firstOrNull()
                        .orEmpty()
                }.orEmpty()
            val pendingApps = allApps.filter { it.isPendingInstall }.associateBy { it.packageName }

            val memoryEntries =
                _downloads.value.values
                    .filter {
                        it.installOutcome == InstallOutcome.DELEGATED_TO_SYSTEM ||
                            it.stage == DownloadStage.Installing
                    }.associateBy { it.packageName }

            val directEntries = mutableMapOf<String, OrchestratedDownload>()
            val aliasesByRealPkg = mutableMapOf<String, OrchestratedDownload>()
            memoryEntries.forEach { (key, entry) ->
                val realPkg = if (key.contains('/')) resolveAliasRealPackage(entry, allApps) else null
                if (realPkg != null) aliasesByRealPkg[realPkg] = entry else directEntries[key] = entry
            }

            val candidates = (pendingApps.keys + directEntries.keys + aliasesByRealPkg.keys).toSortedSet()
            val items =
                candidates.map { packageName ->
                    val aliasEntry = aliasesByRealPkg[packageName]
                    val pendingApp =
                        pendingApps[packageName]
                            ?: tryNonCancel { installedAppsRepository.getAppByPackage(packageName)?.takeIf { it.isPendingInstall } }
                    reconcilePackage(
                        packageName = packageName,
                        entry = _downloads.value[packageName],
                        aliasEntry = aliasEntry,
                        pendingApp = pendingApp,
                        directMemoryCandidate = directEntries.containsKey(packageName),
                        installInFlight =
                            inFlightInstalls.contains(packageName) ||
                                (aliasEntry != null && inFlightInstalls.contains(aliasEntry.packageName)),
                        monitor = packageMonitor,
                    )
                }
            SystemInstallReconcileResult(items)
        }

    private suspend inline fun <T> tryNonCancel(block: () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Orchestrator: non-fatal lookup failed" }
            null
        }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "ReturnCount", "LongParameterList")
    private suspend fun reconcilePackage(
        packageName: String,
        entry: OrchestratedDownload?,
        aliasEntry: OrchestratedDownload?,
        pendingApp: InstalledApp?,
        directMemoryCandidate: Boolean,
        installInFlight: Boolean,
        monitor: PackageMonitor?,
    ): SystemInstallReconcileItem {
        val effectiveEntry = entry ?: aliasEntry
        val memoryCandidate = directMemoryCandidate || aliasEntry != null
        val targetVersionName =
            pendingApp?.pendingInstallVersion ?: pendingApp?.latestVersion ?: effectiveEntry?.releaseTag
        val targetVersionCode = pendingApp?.pendingInstallVersionCode ?: pendingApp?.latestVersionCode

        fun reconcileItem(
            outcome: SystemInstallReconcileOutcome,
            installed: SystemPackageInfo? = null,
            reason: String? = null,
        ): SystemInstallReconcileItem =
            SystemInstallReconcileItem(
                packageName = packageName,
                outcome = outcome,
                targetVersionName = targetVersionName,
                targetVersionCode = targetVersionCode,
                installedVersionName = installed?.versionName,
                installedVersionCode = installed?.versionCode,
                reason = reason,
            )

        if (installInFlight) {
            return reconcileItem(
                SystemInstallReconcileOutcome.STILL_PENDING,
                reason = "install command is still in flight",
            )
        }
        if (installer.hasActiveInstallSession(packageName)) {
            return reconcileItem(
                SystemInstallReconcileOutcome.STILL_PENDING,
                reason = "package installer session is still active or sealed",
            )
        }
        if (monitor == null) return reconcileItem(SystemInstallReconcileOutcome.STILL_PENDING, reason = "package monitor is unavailable")

        val installed =
            try {
                monitor.getInstalledPackageInfo(packageName)?.takeIf { it.isInstalled }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(e) { "Orchestrator: could not query installed package $packageName" }
                return reconcileItem(SystemInstallReconcileOutcome.STILL_PENDING, reason = "installed package query failed")
            }

        if (pendingApp != null) {
            val resolution = pendingApp.pendingInstallResolution(installed)
            if (resolution is PendingInstallResolution.Reached) {
                if (!settlePendingRow(pendingApp, resolution, entry, aliasEntry)) {
                    return reconcileItem(SystemInstallReconcileOutcome.STILL_PENDING, installed, "pending row settlement failed")
                }
                return reconcileItem(SystemInstallReconcileOutcome.SETTLED, installed)
            }

            val handedOff = pendingApp.pendingInstallStartedAt != null || memoryCandidate
            if (!handedOff) {
                return reconcileItem(
                    SystemInstallReconcileOutcome.STILL_PENDING,
                    installed,
                    "parked install has not been handed to the system installer",
                )
            }
            if (!isDefinitelyUnreached(pendingApp, installed)) {
                return reconcileItem(
                    SystemInstallReconcileOutcome.STILL_PENDING,
                    installed,
                    "system version does not prove the install was cancelled",
                )
            }
            if (!rollbackPendingRow(pendingApp, effectiveEntry)) {
                return reconcileItem(SystemInstallReconcileOutcome.STILL_PENDING, installed, "pending row rollback failed")
            }
            finishMemoryRollback(packageName, entry, directMemoryCandidate)
            if (aliasEntry != null) finishMemoryRollback(aliasEntry.packageName, aliasEntry, memoryCandidate = true)
            return reconcileItem(SystemInstallReconcileOutcome.RETURNED_TO_PARKED, installed)
        }

        val memoryEntry =
            effectiveEntry
                ?: return SystemInstallReconcileItem(
                    packageName = packageName,
                    outcome = SystemInstallReconcileOutcome.STILL_PENDING,
                    reason = "no pending install state available",
                )
        return when (memoryEntryTargetVerdict(memoryEntry, installed)) {
            true -> {
                if (entry != null) finishMemorySettlementOnly(packageName, entry)
                if (aliasEntry != null) finishAliasSettlement(aliasEntry)
                reconcileItem(SystemInstallReconcileOutcome.SETTLED, installed)
            }

            false -> {
                if (entry != null) finishMemoryRollback(packageName, entry, memoryCandidate = true)
                if (aliasEntry != null) finishMemoryRollback(aliasEntry.packageName, aliasEntry, memoryCandidate = true)
                reconcileItem(SystemInstallReconcileOutcome.RETURNED_TO_PARKED, installed)
            }

            null -> {
                reconcileItem(
                    SystemInstallReconcileOutcome.STILL_PENDING,
                    installed,
                    "system version does not prove the install was cancelled",
                )
            }
        }
    }

    private suspend fun resolveAliasRealPackage(
        aliasEntry: OrchestratedDownload,
        allApps: List<InstalledApp>,
    ): String? {
        val byPath =
            aliasEntry.filePath?.let { path ->
                allApps.firstOrNull { it.isPendingInstall && it.pendingInstallFilePath == path }
                    ?: allApps.firstOrNull { it.pendingInstallFilePath == path }
            }
        if (byPath != null) return byPath.packageName
        val byAdoption =
            allApps.firstOrNull { it.isPendingInstall && matchesAdoptedApp(aliasEntry, it) }
                ?: allApps.firstOrNull { matchesAdoptedApp(aliasEntry, it) }
        if (byAdoption != null) return byAdoption.packageName
        val filePath = aliasEntry.filePath ?: return null
        if (!File(filePath).exists()) return null
        return extractApkInfoOrNull(filePath, aliasEntry.packageName)?.packageName
    }

    private fun matchesAdoptedApp(
        entry: OrchestratedDownload,
        app: InstalledApp,
    ): Boolean {
        val sameRepo =
            (entry.repoId != null && entry.repoId == app.repoId) ||
                (entry.repoOwner.equals(app.repoOwner, ignoreCase = true) && entry.repoName.equals(app.repoName, ignoreCase = true))
        if (!sameRepo) return false
        val settled =
            !app.isPendingInstall &&
                app.installedVersion == entry.releaseTag &&
                (app.installedAssetName == null || app.installedAssetName == entry.assetName)
        val pending =
            app.isPendingInstall &&
                app.pendingInstallVersion == entry.releaseTag &&
                app.pendingInstallAssetName == entry.assetName
        return settled || pending
    }

    private suspend fun settlePendingRow(
        app: InstalledApp,
        resolution: PendingInstallResolution.Reached,
        entry: OrchestratedDownload?,
        aliasEntry: OrchestratedDownload? = null,
    ): Boolean {
        try {
            installedAppsRepository.settlePendingInstall(
                packageName = app.packageName,
                reached = resolution,
                at = resolution.installedAt ?: Clock.System.now().toEpochMilliseconds(),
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
        deleteParkedFile((entry ?: aliasEntry)?.filePath)
        clearPendingNotification(app.packageName)
        systemInstallSerializer.releasePending(app.packageName)
        finishMemorySettlement(app.packageName, entry)
        if (aliasEntry != null) {
            clearPendingNotification(aliasEntry.packageName)
            systemInstallSerializer.releasePending(aliasEntry.packageName)
            dismiss(aliasEntry.packageName)
        }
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
        val startedAt = app.pendingInstallStartedAt
        val updatedAt = installed.lastUpdateTime
        return if (startedAt != null && updatedAt != null) {
            updatedAt < startedAt
        } else {
            isUnreachedWithoutTimestamp(app, installed)
        }
    }

    private fun isUnreachedWithoutTimestamp(
        app: InstalledApp,
        installed: SystemPackageInfo,
    ): Boolean {
        val targetCode = app.pendingInstallVersionCode ?: app.latestVersionCode ?: 0L
        val parkedTag = app.pendingInstallVersion ?: app.latestVersion
        val hasValidName =
            installed.versionName.isNotBlank() &&
                installed.versionName != SystemPackageInfo.UNKNOWN_VERSION_NAME
        return when {
            targetCode > app.installedVersionCode -> installed.versionCode < targetCode
            targetCode in 1L until app.installedVersionCode -> installed.versionCode != targetCode
            targetCode > 0L -> false
            parkedTag == null -> false
            VersionMath.isTimestampTrackedTag(parkedTag) -> false
            VersionMath.detectScheme(parkedTag) == VersionMath.Scheme.Unknown -> false
            else -> hasValidName
        }
    }

    private suspend fun memoryEntryTargetVerdict(
        entry: OrchestratedDownload,
        installed: SystemPackageInfo?,
    ): Boolean? {
        if (installed == null || !installed.isInstalled) return false
        val apkInfo = entry.filePath?.let { extractApkInfoOrNull(it, entry.assetName) }
        return if (apkInfo != null && apkInfo.versionCode > 0L) {
            when {
                installed.versionCode < apkInfo.versionCode -> false
                installed.versionCode > apkInfo.versionCode -> true
                else -> null
            }
        } else {
            memoryTagTargetVerdict(entry, installed)
        }
    }

    private fun memoryTagTargetVerdict(
        entry: OrchestratedDownload,
        installed: SystemPackageInfo,
    ): Boolean? {
        val targetTag = entry.releaseTag.trim()
        val tagUnusable =
            targetTag.isEmpty() ||
                VersionMath.isTimestampTrackedTag(targetTag) ||
                VersionMath.detectScheme(targetTag) == VersionMath.Scheme.Unknown ||
                installed.versionName.isBlank() ||
                installed.versionName == SystemPackageInfo.UNKNOWN_VERSION_NAME
        val sameName =
            !tagUnusable &&
                (
                    VersionMath.isSameVersion(targetTag, installed.versionName) ||
                        VersionMath.isExactSameVersion(targetTag, installed.versionName)
                )
        return if (tagUnusable || sameName) null else false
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
        deleteParkedFile(entry.filePath)
        finishMemorySettlement(packageName, entry)
    }

    private suspend fun finishAliasSettlement(aliasEntry: OrchestratedDownload) {
        clearPendingNotification(aliasEntry.packageName)
        systemInstallSerializer.releasePending(aliasEntry.packageName)
        deleteParkedFile(aliasEntry.filePath)
        dismiss(aliasEntry.packageName)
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
    private suspend fun markInstallHandoff(
        packageName: String,
        startedAt: Long,
    ) {
        try {
            installedAppsRepository.recordInstallHandoff(packageName, startedAt = startedAt)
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
        val slotKey = installSlotKey(packageName, filePath)
        inFlightInstalls += packageName
        updateEntry(packageName) {
            it.copy(stage = DownloadStage.Installing, installFailureReason = null, errorMessage = null)
        }
        var delegated = false
        return try {
            if (blockStandaloneInstallIfGateFails(packageName, filePath, entry, entryId)) {
                return null
            }
            installer.ensurePermissionsOrThrow(ext)
            systemInstallSerializer.awaitFreeAndMarkPending(slotKey, timeoutMs = 0L)
            val handoffStartedAt = Clock.System.now().toEpochMilliseconds()
            markInstallHandoff(packageName, handoffStartedAt)
            val outcome = installer.install(filePath, ext)
            delegated = outcome == InstallOutcome.DELEGATED_TO_SYSTEM
            if (!delegated) systemInstallSerializer.markCompleted(slotKey)
            adoptUntrackedDownload(entry, filePath, outcome, handoffStartedAt)
            settleCompletedInstall(packageName, filePath, entryId, outcome)
            outcome
        } catch (e: CancellationException) {
            if (!delegated) systemInstallSerializer.markCompleted(slotKey)
            throw e
        } catch (t: Throwable) {
            if (!delegated) systemInstallSerializer.markCompleted(slotKey)
            Logger.e(t) { "Orchestrator: standalone install failed for $packageName" }
            reportInstallFailure(packageName, t.installFailureReason, t.message)
            null
        } finally {
            inFlightInstalls -= packageName
        }
    }

    private suspend fun blockStandaloneInstallIfGateFails(
        packageName: String,
        filePath: String,
        entry: OrchestratedDownload?,
        entryId: String?,
    ): Boolean {
        val trackedTarget = resolveEffectiveGateTarget(packageName) ?: return false
        val apkInfo = extractApkInfoOrNull(filePath, packageName)
        val decision =
            ApkInstallGate.evaluate(
                expectedPackageName = packageName,
                existingTarget = trackedTarget,
                apkInfo = apkInfo,
                allowDowngrade = entry?.allowDowngrade ?: false,
                allowSignerOverride = entry?.allowSignerOverride ?: false,
            )
        if (decision == ApkInstallDecision.Proceed) return false
        Logger.w { "Orchestrator: blocking standalone install for $packageName: $decision" }
        // An older version stays: the app's page asks about it and can still install this file.
        if (decision !is ApkInstallDecision.VersionCodeDowngrade) {
            deleteParkedFile(filePath)
            clearPendingRecordOnDiscard(packageName)
        }
        if (entryId != null) markFailed(packageName, onlyId = entryId, gateConflict = decision)
        return true
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun settleCompletedInstall(
        packageName: String,
        filePath: String,
        entryId: String?,
        outcome: InstallOutcome,
    ) {
        if (outcome == InstallOutcome.COMPLETED) {
            val row = tryNonCancel { installedAppsRepository.getAppByPackage(packageName) }
            if (row != null && (row.isPendingInstall || row.hasPendingIdentity)) {
                val apkInfo = extractApkInfoOrNull(filePath, packageName)
                val sysInfo = tryNonCancel { packageMonitor?.getInstalledPackageInfo(packageName) }
                val versionCode =
                    apkInfo?.versionCode?.takeIf { it > 0L }
                        ?: row.pendingInstallVersionCode?.takeIf { it > 0L }
                        ?: sysInfo?.versionCode
                        ?: row.installedVersionCode
                val versionName =
                    apkInfo?.versionName?.takeIf { it.isNotBlank() }
                        ?: sysInfo?.versionName?.takeIf { it.isNotBlank() }
                        ?: row.pendingInstallVersion
                        ?: row.latestVersion
                        ?: row.installedVersion
                val resolvedTag =
                    row.pendingInstallVersion
                        ?: row.latestVersion
                        ?: versionName
                val settledAt = sysInfo?.lastUpdateTime ?: Clock.System.now().toEpochMilliseconds()
                tryNonCancel {
                    installedAppsRepository.settlePendingInstall(
                        packageName = packageName,
                        reached =
                            PendingInstallResolution.Reached(
                                resolvedTag = resolvedTag,
                                versionName = versionName,
                                versionCode = versionCode,
                                installedAt = settledAt,
                            ),
                        at = settledAt,
                    )
                }
            }
            tryNonCancel { installedAppsRepository.discardParkedInstall(packageName, filePath) }
            clearPendingNotification(packageName)
        }
        if (entryId != null) {
            updateEntry(packageName, onlyId = entryId) { it.copy(stage = DownloadStage.Completed, installOutcome = outcome) }
        }
    }

    // Without an outcome the file only waits. Returns the package whose row holds the download now.
    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    private suspend fun adoptUntrackedDownload(
        entry: OrchestratedDownload?,
        filePath: String,
        outcome: InstallOutcome?,
        handoffStartedAt: Long?,
    ): String? {
        if (entry == null) return null
        return try {
            val repoId = entry.repoId ?: return null
            val apkInfo = extractApkInfoOrNull(filePath, entry.assetName) ?: return null
            val packageName = apkInfo.packageName
            val isPending = outcome != InstallOutcome.COMPLETED
            val now = Clock.System.now().toEpochMilliseconds()
            val settledAt =
                if (isPending) {
                    now
                } else {
                    tryNonCancel { packageMonitor?.getInstalledPackageInfo(packageName)?.lastUpdateTime } ?: now
                }
            val entryDigest = ArtifactDigest.canonical(entry.assetDigest)
            val existing = installedAppsRepository.getAppByPackage(packageName)
            if (existing != null) {
                if (entry.packageName == packageName) return null
                val isSavedAlready =
                    outcome == null && existing.isPendingInstall && existing.pendingInstallFilePath == filePath
                if (isSavedAlready) return packageName
                val resolvedExistingDigest =
                    entryDigest ?: ArtifactDigest.canonical(existing.pendingInstallAssetDigest).takeIf {
                        existing.pendingInstallFilePath == filePath
                    }
                installedAppsRepository.updateApp(
                    buildAdoptedUpdate(
                        existing,
                        entry.copy(assetDigest = resolvedExistingDigest),
                        apkInfo,
                        filePath,
                        isPending,
                        handoffStartedAt,
                        settledAt,
                    ),
                )
                if (isPending) deleteSupersededParkedFile(existing.pendingInstallFilePath, filePath)
                return packageName
            }
            val pickedVariant =
                AssetVariant.fingerprintFromPickedAsset(
                    pickedAssetName = entry.assetName,
                    siblingAssetCount = entry.siblingAssetCount,
                    releaseTag = entry.releaseTag,
                )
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
                    appName = apkInfo.appName.ifBlank { entry.displayAppName },
                    installSource = InstallSource.THIS_APP,
                    installedAt = now,
                    lastCheckedAt = 0L,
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
                    installedAssetDigest = entryDigest.takeUnless { isPending },
                    installedReleasePublishedAt = entry.releasePublishedAt.takeUnless { isPending },
                    boundAt = settledAt.takeUnless { isPending },
                    pendingInstallFilePath = filePath.takeIf { isPending },
                    pendingInstallVersion = entry.releaseTag.takeIf { isPending },
                    pendingInstallAssetName = entry.assetName.takeIf { isPending },
                    pendingInstallReleaseId = entry.releaseId.takeIf { isPending },
                    pendingInstallAssetId = entry.assetId.takeIf { isPending && it > 0L },
                    pendingInstallAssetDigest = entryDigest.takeIf { isPending },
                    pendingInstallReleasePublishedAt = entry.releasePublishedAt.takeIf { isPending },
                    pendingInstallStartedAt = handoffStartedAt.takeIf { isPending },
                    pendingInstallVersionCode = apkInfo.versionCode.takeIf { isPending },
                    preferredAssetVariant = pickedVariant?.variant,
                    preferredAssetTokens = pickedVariant?.tokens?.let(AssetVariant::serializeTokens),
                    assetGlobPattern = pickedVariant?.glob,
                    pickedAssetIndex = entry.pickedAssetIndex,
                    pickedAssetSiblingCount = entry.siblingAssetCount.takeIf { it > 0 },
                    includePreReleases = tryNonCancel { tweaksRepository?.getIncludePreReleases()?.firstOrNull() } ?: false,
                    sourceHost = entry.sourceHost,
                ),
            )
            if (!isPending) {
                deleteParkedFile(filePath)
            }
            Logger.i { "Orchestrator: adopted $packageName into the library (pending=$isPending)" }
            packageName
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Logger.w(t) { "Orchestrator: failed to adopt ${entry.packageName}" }
            null
        }
    }

    private suspend fun extractApkInfoOrNull(
        filePath: String,
        label: String,
    ) = tryNonCancel { installer.getApkInfoExtractor().extractPackageInfo(filePath) }
        .also { if (it == null) Logger.w { "Orchestrator: could not extract package info for $label" } }

    @Suppress("LongParameterList")
    private fun buildAdoptedUpdate(
        existing: InstalledApp,
        entry: OrchestratedDownload,
        apkInfo: zed.rainxch.core.domain.model.apk.ApkPackageInfo,
        filePath: String,
        isPending: Boolean,
        handoffStartedAt: Long?,
        now: Long,
    ): InstalledApp {
        val assetId = entry.assetId.takeIf { it > 0L }
        val inheritedPublishedAt =
            existing.latestReleasePublishedAt.takeIf {
                entry.releaseId != null && existing.latestReleaseId == entry.releaseId
            }
        return if (isPending) {
            existing
                .stageInstall(
                    releaseId = entry.releaseId,
                    assetId = assetId,
                    assetDigest = entry.assetDigest,
                    releasePublishedAt = inheritedPublishedAt,
                    startedAt = handoffStartedAt,
                    pendingInstallVersionCode = apkInfo.versionCode,
                ).copy(
                    pendingInstallFilePath = filePath,
                    pendingInstallVersion = entry.releaseTag,
                    pendingInstallAssetName = entry.assetName,
                    installedAt = if (existing.isReallyInstalled()) existing.installedAt else now,
                )
        } else {
            existing.confirmInstall(
                tag = entry.releaseTag,
                releaseId = entry.releaseId,
                assetId = assetId,
                assetDigest = entry.assetDigest,
                releasePublishedAt = inheritedPublishedAt,
                assetName = entry.assetName,
                assetUrl = entry.downloadUrl,
                versionName = apkInfo.versionName,
                versionCode = apkInfo.versionCode,
                signingFingerprint = apkInfo.signingFingerprint,
                at = now,
            )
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
        onlyId: String? = null,
        reason: InstallFailureReason? = null,
        gateConflict: ApkInstallDecision? = null,
        failureCode: FailureCode? = null,
    ) {
        stateMutex.withLock {
            _downloads.update { state ->
                val current = state[packageName] ?: return@update state
                if (onlyId != null && current.id != onlyId) return@update state
                state + (
                    packageName to
                        current.copy(
                            stage = DownloadStage.Failed,
                            errorMessage = null,
                            installFailureReason = reason,
                            gateConflict = gateConflict,
                            failureCode = failureCode,
                        )
                )
            }
        }
    }

    private fun generateId(): String = Uuid.random().toString()
}

private const val COMPLETE_PERCENT = 100

private val LOCAL_FAILURE_CODES = setOf(FailureCode.InsufficientStorage, FailureCode.ResourceStuck)
private val NETWORK_FAILURE_KINDS =
    setOf(
        DownloadFailureKind.StallTimeout,
        DownloadFailureKind.TlsError,
        DownloadFailureKind.DnsError,
        DownloadFailureKind.ConnectTimeout,
        DownloadFailureKind.PeerConnectionClosed,
    )

// AuthRequired tells the user that the file was replaced or removed. A plain 401 or 403 does not mean that.
private fun Throwable.downloadFailureCode(spec: DownloadSpec): FailureCode =
    when {
        this is AssetSourceGoneException -> failureCode
        this is DownloadFailureException && targetDirectoryUnavailable -> FailureCode.Unexpected
        this is DownloadFailureException && failureCode in LOCAL_FAILURE_CODES -> failureCode
        this !is DownloadFailureException && this !is IOException -> FailureCode.Unexpected
        spec.comesOnlyFromMirrors() -> FailureCode.MirrorFailed
        this is DownloadFailureException -> failureCode.takeUnless { it == FailureCode.AuthRequired } ?: FailureCode.Unexpected
        DownloadDiagnostics.classifyFailure(this) in NETWORK_FAILURE_KINDS -> FailureCode.NetworkUnreachable
        else -> FailureCode.Unexpected
    }

private fun DownloadSpec.comesOnlyFromMirrors(): Boolean =
    MirrorRewriter.classify(asset.downloadUrl) == TrafficKind.RELEASE_ASSET &&
        !ProxyManager.isDirectAllowed(TrafficKind.RELEASE_ASSET)

private fun OrchestratedDownload.withProgress(progress: DownloadProgress): OrchestratedDownload {
    val bytes = progress.bytesDownloaded
    val total = progress.totalBytes?.takeIf { it > 0L } ?: assetSize.takeIf { it > 0L && bytes <= it }
    // A mirror can stream without a length. The release size is only an estimate until the downloader finishes.
    val percent =
        progress.percent ?: total?.let {
            (bytes.toDouble() * COMPLETE_PERCENT / it).toInt().coerceAtMost(COMPLETE_PERCENT - 1)
        }
    val liveStage =
        when (stage) {
            DownloadStage.Queued, DownloadStage.Downloading -> if (progress.isQueued) DownloadStage.Queued else DownloadStage.Downloading
            else -> stage
        }
    return copy(stage = liveStage, bytesDownloaded = bytes, totalBytes = total, progressPercent = percent)
}

private fun DownloadSpec.replacesFileOf(requested: DownloadSpec): Boolean =
    releaseTag == requested.releaseTag && requested.asset.id > 0L && asset.id > requested.asset.id

private fun OrchestratedDownload.isActiveStage(): Boolean =
    stage != DownloadStage.Failed &&
        stage != DownloadStage.Cancelled &&
        stage != DownloadStage.Paused &&
        stage != DownloadStage.Completed

private fun OrchestratedDownload.isCrossSaveAndInstallInFlight(spec: DownloadSpec): Boolean =
    (stage == DownloadStage.Queued || stage == DownloadStage.Downloading) &&
        ((installPolicy == InstallPolicy.SaveOnly) != (spec.installPolicy == InstallPolicy.SaveOnly))

private val OrchestratedDownload.isSavedArchive: Boolean
    get() = installPolicy == InstallPolicy.SaveOnly && stage == DownloadStage.Completed

private val InstallPolicy.priority: Int
    get() =
        when (this) {
            InstallPolicy.ExternalHandoff -> -1
            InstallPolicy.DeferUntilUserAction -> 0
            InstallPolicy.InstallWhileForeground -> 1
            InstallPolicy.AlwaysInstall -> 2
            InstallPolicy.SaveOnly -> Int.MAX_VALUE
        }
