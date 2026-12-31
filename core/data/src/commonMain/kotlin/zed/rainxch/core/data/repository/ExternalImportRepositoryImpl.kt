package zed.rainxch.core.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import co.touchlab.kermit.Logger
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.local.db.dao.ExternalLinkDao
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.dao.SigningFingerprintDao
import zed.rainxch.core.data.local.db.entities.ExternalLinkEntity
import zed.rainxch.core.data.local.db.entities.SigningFingerprintEntity
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ExternalMatchApi
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.secure.safeGet
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.ExternalMatchSession
import zed.rainxch.core.domain.repository.ExternalMatchSessionStatus
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.userRetryIf
import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.ExternalAppScanner
import zed.rainxch.core.domain.system.ExternalDecisionSnapshot
import zed.rainxch.core.domain.system.ExternalLinkState
import zed.rainxch.core.domain.system.InstallerKind
import zed.rainxch.core.domain.system.RepoMatchResult
import zed.rainxch.core.domain.system.RepoMatchSource
import zed.rainxch.core.domain.system.RepoMatchSuggestion
import zed.rainxch.core.domain.system.ScanResult
import kotlin.time.Clock
import zed.rainxch.core.domain.model.repository.StarredRepository as StarredRepoModel

private data class ExternalMatchWakeSource(
    val sourceKey: String,
    val host: String,
)

private val BACKEND_WAKE_SOURCE =
    ExternalMatchWakeSource(
        sourceKey = GatewayNetworkRunner.BACKEND_GROUP,
        host = GatewayNetworkRunner.BACKEND_HOST,
    )

private fun ExternalForgejoSearchTask.toWakeSource(): ExternalMatchWakeSource {
    val normalizedHost = host.trim().lowercase()
    return ExternalMatchWakeSource(sourceKey = "forgejo:$normalizedHost", host = normalizedHost)
}

private fun canWakeOnAvailability(
    gateway: NetworkGateway,
    parkedGeneration: Long,
    capBlockedSources: List<ExternalMatchWakeSource>,
    wasCapBlocked: Boolean,
): Boolean {
    if (gateway.networkGeneration != parkedGeneration) return true
    return wasCapBlocked &&
        capBlockedSources.any { source ->
            gateway.effectiveCapForSource(source.sourceKey, source.host) > 0
        }
}

@Suppress("LargeClass", "LongParameterList")
class ExternalImportRepositoryImpl(
    private val scanner: ExternalAppScanner,
    private val externalLinkDao: ExternalLinkDao,
    private val installedAppDao: InstalledAppDao,
    private val signingFingerprintDao: SigningFingerprintDao,
    private val ksafe: KSafe,
    private val legacyDataStore: DataStore<Preferences>,
    private val externalMatchApi: ExternalMatchApi,
    private val backendClient: BackendApiClient,
    private val forgejoClientRegistry: ForgejoClientRegistry,
    private val tweaksRepository: TweaksRepository,
    private val starredRepository: StarredRepository,
    private val gateway: NetworkGateway? = null,
    private val appScope: CoroutineScope,
    private val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
) : ExternalImportRepository {
    private val networkHelper =
        ExternalImportNetworkHelper(
            externalMatchApi = externalMatchApi,
            backendClient = backendClient,
            forgejoClientRegistry = forgejoClientRegistry,
            tweaksRepository = tweaksRepository,
            gateway = gateway,
        )
    private val candidateSnapshot = MutableStateFlow<Map<String, ExternalAppCandidate>>(emptyMap())
    private val _matchSession = MutableStateFlow(ExternalMatchSession())
    override val matchSession: StateFlow<ExternalMatchSession> = _matchSession.asStateFlow()
    private val sessionMutex = Mutex()
    private var nextSessionId = 0L
    private var activeSession: MatchSessionHandle? = null

    override fun pendingCandidatesFlow(): Flow<List<ExternalAppCandidate>> =
        combine(
            candidateSnapshot,
            externalLinkDao.observePendingReview(),
        ) { snapshot, pendingRows ->
            val pendingPackages = pendingRows.map { it.packageName }.toSet()
            pendingPackages.mapNotNull { snapshot[it] }
        }

    override fun pendingCandidateCountFlow(): Flow<Int> = externalLinkDao.observePendingReviewCount()

    override suspend fun scheduleInitialScanIfNeeded() {
        migrateLegacyInitialScanFlag()
        val firstLaunch =
            runCatching {
                ksafe.safeGet<Long?>(K_INITIAL_SCAN_AT, null)
            }.getOrNull() == null
        runCatching {
            runFullScan()
        }.onSuccess {
            if (firstLaunch) markInitialScanComplete()
        }.onFailure {
            Logger.w(it) { "External scan failed; will retry on next launch." }
        }
    }

    override suspend fun runFullScan(includeUnverified: Boolean): ScanResult {
        val started = nowMillis()
        val granted = scanner.isPermissionGranted()
        val rawCandidates = scanner.snapshot()
        // Apps already tracked by the store are not link candidates 鈥?offering them
        // would let the user re-link an already-managed app and create a conflicting
        // entry (GH#729). prunePendingReviewNotIn below also clears any stale rows.
        val trackedPackages =
            runCatching { installedAppDao.getTrackedPackageNames().toSet() }.getOrDefault(emptySet())
        val candidates =
            (
                if (includeUnverified) {
                    rawCandidates
                } else {
                    rawCandidates.filter { hasPositiveEvidence(it) }
                }
            ).filterNot { it.packageName in trackedPackages }
        candidateSnapshot.update { candidates.associateBy { it.packageName } }

        val now = nowMillis()
        var newCandidates = 0
        var pendingReview = 0
        var preservedDecisions = 0

        candidates.forEach { candidate ->
            val existing = externalLinkDao.get(candidate.packageName)
            val updated = mergeCandidate(existing, candidate, now)
            if (existing == null) newCandidates++
            if (updated.state == ExternalLinkState.PENDING_REVIEW.name) pendingReview++
            if (existing != null && updated.state != ExternalLinkState.PENDING_REVIEW.name) preservedDecisions++
            externalLinkDao.upsert(updated)
        }

        val livePackages = candidates.map { it.packageName }.toSet()
        runCatching { externalLinkDao.prunePendingReviewNotIn(livePackages) }
            .onFailure { Logger.d { "prune pending failed: ${it.message}" } }

        val durationMs = nowMillis() - started

        return ScanResult(
            totalCandidates = candidates.size,
            newCandidates = newCandidates,
            autoLinked = 0,
            pendingReview = pendingReview,
            durationMillis = durationMs,
            permissionGranted = granted,
        )
    }

    override suspend fun runDeltaScan(changedPackageNames: Set<String>): ScanResult {
        val started = nowMillis()
        val granted = scanner.isPermissionGranted()
        val now = nowMillis()
        var newCandidates = 0
        var pendingReview = 0
        val deltaCandidates = mutableListOf<ExternalAppCandidate>()
        val trackedPackages =
            runCatching { installedAppDao.getTrackedPackageNames().toSet() }.getOrDefault(emptySet())

        changedPackageNames.forEach { pkg ->
            val rawCandidate = scanner.snapshotSingle(pkg)
            val existing = externalLinkDao.get(pkg)

            if (pkg in trackedPackages) {
                if (existing != null) externalLinkDao.deleteByPackageName(pkg)
                return@forEach
            }

            if (rawCandidate == null) {
                if (existing != null) {
                    externalLinkDao.deleteByPackageName(pkg)
                }
                return@forEach
            }

            if (!hasPositiveEvidence(rawCandidate)) {
                if (existing?.state == ExternalLinkState.PENDING_REVIEW.name) {
                    externalLinkDao.deleteByPackageName(pkg)
                }
                return@forEach
            }

            deltaCandidates += rawCandidate
            val updated = mergeCandidate(existing, rawCandidate, now)
            if (existing == null) newCandidates++
            if (updated.state == ExternalLinkState.PENDING_REVIEW.name) pendingReview++
            externalLinkDao.upsert(updated)
        }

        if (deltaCandidates.isNotEmpty()) {
            candidateSnapshot.update { current ->
                current.toMutableMap().apply {
                    deltaCandidates.forEach { put(it.packageName, it) }
                }
            }
        }

        return ScanResult(
            totalCandidates = deltaCandidates.size,
            newCandidates = newCandidates,
            autoLinked = 0,
            pendingReview = pendingReview,
            durationMillis = nowMillis() - started,
            permissionGranted = granted,
        )
    }

    override suspend fun resolveMatches(candidates: List<ExternalAppCandidate>): List<RepoMatchResult> = startMatchSession(candidates)

    @Suppress("ComplexCondition")
    override suspend fun startMatchSession(candidates: List<ExternalAppCandidate>): List<RepoMatchResult> {
        if (candidates.isEmpty()) return emptyList()
        val handle =
            sessionMutex.withLock {
                val existing = activeSession
                if (
                    existing != null &&
                    existing.candidates == candidates &&
                    (existing.job.isActive || _matchSession.value.status == ExternalMatchSessionStatus.COMPLETED)
                ) {
                    existing
                } else {
                    existing?.let { old ->
                        val oldState = _matchSession.value.takeIf { it.sessionId == old.id }
                        old.completion.complete(oldState?.results.orEmpty())
                        old.job.cancel()
                    }
                    val id = ++nextSessionId
                    val retry = Channel<Unit>(Channel.CONFLATED)
                    val completion = CompletableDeferred<List<RepoMatchResult>>()
                    _matchSession.value =
                        ExternalMatchSession(
                            sessionId = id,
                            status = ExternalMatchSessionStatus.RUNNING,
                            candidates = candidates,
                        )
                    lateinit var created: MatchSessionHandle
                    val job =
                        appScope.launch(start = CoroutineStart.LAZY) {
                            runMatchSession(created, candidates)
                        }
                    created =
                        MatchSessionHandle(
                            id = id,
                            candidates = candidates,
                            job = job,
                            completion = completion,
                            retry = retry,
                        )
                    activeSession = created
                    job.start()
                    created
                }
            }
        return handle.completion.await()
    }

    override suspend fun retryMatchSession() {
        val handle = sessionMutex.withLock { activeSession } ?: return
        if (_matchSession.value.status == ExternalMatchSessionStatus.WAITING_FOR_NETWORK) {
            handle.retry.trySend(Unit)
        }
    }

    override suspend fun closeMatchSession() {
        sessionMutex.withLock {
            val existing = activeSession ?: return@withLock
            val current = _matchSession.value
            val partial = if (current.sessionId == existing.id) current.results else emptyList()
            existing.job.cancel()
            existing.completion.complete(partial)
            _matchSession.value =
                ExternalMatchSession(
                    sessionId = existing.id,
                    status = ExternalMatchSessionStatus.CLOSED,
                    candidates = existing.candidates,
                    results = partial,
                    pendingPackageNames = emptySet(),
                    failureCode = null,
                )
            activeSession = null
        }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "NestedBlockDepth", "LoopWithTooManyJumpStatements", "ThrowsCount")
    private suspend fun runMatchSession(
        handle: MatchSessionHandle,
        candidates: List<ExternalAppCandidate>,
    ) {
        val batches = candidates.chunked(ExternalImportNetworkHelper.MATCH_BATCH_SIZE)
        val fingerprintHits =
            buildMap {
                candidates.forEach { candidate ->
                    val fp = candidate.signingFingerprint ?: return@forEach
                    val hit =
                        runCatching { signingFingerprintDao.lookup(fp) }
                            .onFailure { Logger.d { "signing fingerprint lookup failed: ${it.message}" } }
                            .getOrNull() ?: return@forEach
                    put(
                        candidate.packageName,
                        RepoMatchSuggestion(
                            owner = hit.repoOwner,
                            repo = hit.repoName,
                            confidence = resolveFingerprintConfidence(candidate, hit.repoName),
                            source = RepoMatchSource.FINGERPRINT,
                        ),
                    )
                }
            }
        val backendResults = mutableMapOf<String, MutableList<RepoMatchSuggestion>>()
        val completedBackendBatches = mutableSetOf<Int>()
        var forgejoTasks: List<ExternalForgejoSearchTask>? = null
        val completedForgejoTasks = mutableSetOf<ExternalForgejoSearchTask>()
        val forgejoHits = mutableMapOf<String, MutableList<RepoMatchSuggestion>>()
        var blockedWakeSources: List<ExternalMatchWakeSource> = emptyList()
        var isUserRetry = false

        fun allBackendBatchesDone(): Boolean = completedBackendBatches.size == batches.size

        @Suppress("ReturnCount")
        fun completedPackages(): Set<String> {
            if (!allBackendBatchesDone()) {
                return batches
                    .withIndex()
                    .filter { it.index in completedBackendBatches }
                    .flatMap { it.value }
                    .mapTo(mutableSetOf()) { it.packageName }
            }
            val tasks = forgejoTasks ?: return candidates.mapTo(mutableSetOf()) { it.packageName }
            val pendingTaskPackages =
                tasks.filter { it !in completedForgejoTasks }.mapTo(mutableSetOf()) { it.packageName }
            return candidates.mapTo(mutableSetOf()) { it.packageName } - pendingTaskPackages
        }

        fun bestConfidence(candidate: ExternalAppCandidate): Double =
            listOfNotNull(
                candidate.manifestHint?.confidence,
                fingerprintHits[candidate.packageName]?.confidence,
                backendResults[candidate.packageName]?.maxOfOrNull { it.confidence },
                forgejoHits[candidate.packageName]?.maxOfOrNull { it.confidence },
            ).maxOrNull() ?: 0.0

        fun rawResults(
            packages: Set<String>,
            starred: List<StarredRepoModel>,
        ): List<RepoMatchResult> {
            val starredEligible =
                candidates
                    .filter { bestConfidence(it) < ExternalImportNetworkHelper.FORGEJO_SEARCH_SKIP_THRESHOLD }
                    .mapTo(mutableSetOf()) { it.packageName }
            return candidates
                .filter { it.packageName in packages }
                .map { candidate ->
                    val suggestions = mutableListOf<RepoMatchSuggestion>()
                    candidate.manifestHint?.let { hint ->
                        suggestions +=
                            RepoMatchSuggestion(
                                owner = hint.owner,
                                repo = hint.repo,
                                confidence = hint.confidence,
                                source = RepoMatchSource.MANIFEST,
                            )
                    }
                    fingerprintHits[candidate.packageName]?.let { suggestions += it }
                    backendResults[candidate.packageName]?.let { suggestions += it }
                    forgejoHits[candidate.packageName]?.let { suggestions += it }
                    if (candidate.packageName in starredEligible) {
                        suggestions += starredMatches(candidate, starred)
                    }
                    val deduped = mergeMatchSuggestions(candidate, suggestions)
                    RepoMatchResult(packageName = candidate.packageName, suggestions = deduped)
                }
        }

        fun publish(
            status: ExternalMatchSessionStatus,
            results: List<RepoMatchResult>,
            failureCode: FailureCode?,
        ) {
            val completed = completedPackages()
            _matchSession.update { current ->
                if (current.sessionId != handle.id) {
                    current
                } else {
                    ExternalMatchSession(
                        sessionId = handle.id,
                        status = status,
                        candidates = candidates,
                        results = results,
                        pendingPackageNames =
                            if (status == ExternalMatchSessionStatus.COMPLETED) {
                                emptySet()
                            } else {
                                candidates.mapTo(mutableSetOf()) { it.packageName } - completed
                            },
                        failureCode = failureCode,
                    )
                }
            }
        }

        try {
            while (true) {
                publish(
                    status = ExternalMatchSessionStatus.RUNNING,
                    results = rawResults(completedPackages(), emptyList()),
                    failureCode = null,
                )
                blockedWakeSources = emptyList()
                var failure: Throwable? = null
                try {
                    if (!allBackendBatchesDone()) {
                        for ((index, batch) in batches.withIndex()) {
                            if (index in completedBackendBatches) continue
                            val outcome =
                                withContext(userRetryIf(isUserRetry)) {
                                    networkHelper.matchExternalBatch(batch, index)
                                }
                            if (outcome.failure != null) {
                                failure = outcome.failure
                                blockedWakeSources = listOf(BACKEND_WAKE_SOURCE)
                                break
                            }
                            outcome.results.forEach { (packageName, suggestions) ->
                                backendResults.getOrPut(packageName) { mutableListOf() }.addAll(suggestions)
                            }
                            completedBackendBatches += index
                        }
                    }
                    if (failure == null && allBackendBatchesDone()) {
                        val tasks =
                            forgejoTasks
                                ?: networkHelper
                                    .prepareForgejoSearchTasks(candidates, fingerprintHits, backendResults)
                                    .also { forgejoTasks = it }
                        val pendingTasks = tasks.filter { it !in completedForgejoTasks }
                        if (pendingTasks.isNotEmpty()) {
                            blockedWakeSources =
                                pendingTasks
                                    .map { it.toWakeSource() }
                                    .distinct()
                            val outcome =
                                withContext(userRetryIf(isUserRetry)) {
                                    networkHelper.searchForgejoTasks(pendingTasks)
                                }
                            outcome.hitsByPackage.forEach { (packageName, suggestions) ->
                                forgejoHits.getOrPut(packageName) { mutableListOf() }.addAll(suggestions)
                            }
                            val failed = outcome.failedTasks.toSet()
                            val skipSlowDefaultSource =
                                allBackendBatchesDone() &&
                                    gateway?.isOfflineSuspended() != true &&
                                    outcome.failure?.isSlowDefaultForgejoSearchFailure() == true
                            val skippedDefaultTasks =
                                if (skipSlowDefaultSource) {
                                    outcome.failedTasks.filter { task -> isDefaultForgejoSearchHost(task.host) }.toSet()
                                } else {
                                    emptySet()
                                }
                            val unresolvedFailed = failed - skippedDefaultTasks
                            completedForgejoTasks += pendingTasks.filter { it !in unresolvedFailed }
                            if (unresolvedFailed.isNotEmpty()) {
                                blockedWakeSources =
                                    unresolvedFailed
                                        .map { it.toWakeSource() }
                                        .distinct()
                                failure = outcome.failure
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = e
                }

                val failureValue = failure
                if (failureValue != null) {
                    val failureCode = failureValue.toExternalMatchFailureCode()
                    val partial = rawResults(completedPackages(), emptyList())
                    val pendingCount =
                        candidates.size - completedPackages().size
                    val wakeReason =
                        awaitSessionWake(handle, blockedWakeSources) {
                            publish(
                                status = ExternalMatchSessionStatus.WAITING_FOR_NETWORK,
                                results = partial,
                                failureCode = failureCode,
                            )
                            reporter.report(
                                SchedulingFallbackEvent(
                                    fallbackKind = "ExternalMatchParked",
                                    severity = DiagnosticSeverity.INFO,
                                    outcome = "parked",
                                    stage = "external-import-match",
                                    detailCode = failureCode.wireName,
                                    extraData =
                                        mapOf(
                                            "pendingPackages" to pendingCount.toString(),
                                            "candidates" to candidates.size.toString(),
                                        ),
                                ),
                            )
                        }
                    isUserRetry = wakeReason == WAKE_REASON_RETRY
                    reporter.report(
                        SchedulingFallbackEvent(
                            fallbackKind = "ExternalMatchResumed",
                            severity = DiagnosticSeverity.INFO,
                            outcome = "resumed",
                            stage = "external-import-match",
                            detailCode = wakeReason,
                            extraData =
                                mapOf(
                                    "pendingPackages" to pendingCount.toString(),
                                    "networkGeneration" to (gateway?.networkGeneration ?: 0L).toString(),
                                ),
                        ),
                    )
                    continue
                }

                val starredEligible =
                    candidates
                        .filter { bestConfidence(it) < ExternalImportNetworkHelper.FORGEJO_SEARCH_SKIP_THRESHOLD }
                        .mapTo(mutableSetOf()) { it.packageName }
                val starred =
                    if (starredEligible.isEmpty()) {
                        emptyList()
                    } else {
                        try {
                            starredRepository.getAllStarred().first()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Logger.d { "starred fetch for match failed: ${e.message}" }
                            emptyList()
                        }
                    }
                val finalResults =
                    networkHelper.dropSuggestionsWithoutReleases(
                        rawResults(candidates.mapTo(mutableSetOf()) { it.packageName }, starred),
                    )
                publish(
                    status = ExternalMatchSessionStatus.COMPLETED,
                    results = finalResults,
                    failureCode = null,
                )
                handle.completion.complete(finalResults)
                return
            }
        } catch (e: CancellationException) {
            val current = _matchSession.value
            if (current.sessionId == handle.id) {
                _matchSession.value =
                    current.copy(
                        status = ExternalMatchSessionStatus.CLOSED,
                        pendingPackageNames = emptySet(),
                    )
                handle.completion.complete(current.results)
            }
            throw e
        }
    }

    private suspend fun awaitSessionWake(
        handle: MatchSessionHandle,
        blockedSources: List<ExternalMatchWakeSource>,
        onWaiting: suspend () -> Unit,
    ): String {
        val activeGateway = gateway
        if (activeGateway == null) {
            onWaiting()
            handle.retry.receive()
            return WAKE_REASON_RETRY
        }
        val parkedGeneration = activeGateway.networkGeneration
        val blocked = blockedSources.distinct()
        val capBlockedSources =
            blocked.filter { source -> activeGateway.effectiveCapForSource(source.sourceKey, source.host) <= 0 }
        val wasCapBlocked = capBlockedSources.isNotEmpty()
        val availability = Channel<Unit>(Channel.CONFLATED)
        return coroutineScope {
            val subscription =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    activeGateway.availabilitySignals.collect { availability.trySend(Unit) }
                }
            try {
                if (canWakeOnAvailability(activeGateway, parkedGeneration, capBlockedSources, wasCapBlocked)) {
                    return@coroutineScope "availability"
                }
                onWaiting()
                var wakeReason: String? = null
                if (canWakeOnAvailability(activeGateway, parkedGeneration, capBlockedSources, wasCapBlocked)) {
                    wakeReason = "availability"
                } else {
                    while (wakeReason == null) {
                        val retryRequested =
                            select<Boolean> {
                                availability.onReceive { false }
                                handle.retry.onReceive { true }
                            }
                        wakeReason =
                            when {
                                retryRequested -> WAKE_REASON_RETRY

                                canWakeOnAvailability(
                                    activeGateway,
                                    parkedGeneration,
                                    capBlockedSources,
                                    wasCapBlocked,
                                ) -> "availability"

                                else -> null
                            }
                    }
                }
                wakeReason
            } finally {
                subscription.cancel()
            }
        }
    }

    override suspend fun linkManually(
        packageName: String,
        owner: String,
        repo: String,
        source: String,
    ): Result<Unit> {
        val now = nowMillis()
        return runCatching {
            val existing = externalLinkDao.get(packageName)
            val base =
                existing ?: ExternalLinkEntity(
                    packageName = packageName,
                    state = ExternalLinkState.MATCHED.name,
                    repoOwner = owner,
                    repoName = repo,
                    matchSource = source,
                    matchConfidence = 1.0,
                    signingFingerprint = null,
                    installerKind = null,
                    firstSeenAt = now,
                    lastReviewedAt = now,
                    skipExpiresAt = null,
                )
            externalLinkDao.upsert(
                base.copy(
                    state = ExternalLinkState.MATCHED.name,
                    repoOwner = owner,
                    repoName = repo,
                    matchSource = source,
                    matchConfidence = 1.0,
                    lastReviewedAt = now,
                ),
            )
        }.onFailure { if (it is CancellationException) throw it }
    }

    override suspend fun skipPackage(
        packageName: String,
        neverAsk: Boolean,
    ) {
        val existing = externalLinkDao.get(packageName)
        val state = if (neverAsk) ExternalLinkState.NEVER_ASK else ExternalLinkState.SKIPPED
        val now = nowMillis()
        val skipExpiresAt = if (neverAsk) null else now + SKIP_TTL_MILLIS
        val row =
            existing?.copy(
                state = state.name,
                lastReviewedAt = now,
                skipExpiresAt = skipExpiresAt,
            ) ?: ExternalLinkEntity(
                packageName = packageName,
                state = state.name,
                repoOwner = null,
                repoName = null,
                matchSource = null,
                matchConfidence = null,
                signingFingerprint = null,
                installerKind = null,
                firstSeenAt = now,
                lastReviewedAt = now,
                skipExpiresAt = skipExpiresAt,
            )
        externalLinkDao.upsert(row)
    }

    override suspend fun unlink(packageName: String) {
        externalLinkDao.deleteByPackageName(packageName)
        candidateSnapshot.update { it - packageName }
    }

    override suspend fun snapshotDecision(packageName: String): ExternalDecisionSnapshot? {
        val row = externalLinkDao.get(packageName) ?: return null
        return ExternalDecisionSnapshot(
            packageName = row.packageName,
            state = runCatching { ExternalLinkState.valueOf(row.state) }.getOrNull(),
            repoOwner = row.repoOwner,
            repoName = row.repoName,
            matchSource = row.matchSource,
            matchConfidence = row.matchConfidence,
            skipExpiresAt = row.skipExpiresAt,
        )
    }

    override suspend fun restoreDecision(snapshot: ExternalDecisionSnapshot) {
        val now = nowMillis()
        val state = snapshot.state ?: ExternalLinkState.PENDING_REVIEW
        val existing = externalLinkDao.get(snapshot.packageName)
        externalLinkDao.upsert(
            (
                existing ?: ExternalLinkEntity(
                    packageName = snapshot.packageName,
                    state = state.name,
                    repoOwner = snapshot.repoOwner,
                    repoName = snapshot.repoName,
                    matchSource = snapshot.matchSource,
                    matchConfidence = snapshot.matchConfidence,
                    signingFingerprint = null,
                    installerKind = null,
                    firstSeenAt = now,
                    lastReviewedAt = now,
                    skipExpiresAt = snapshot.skipExpiresAt,
                )
            ).copy(
                state = state.name,
                repoOwner = snapshot.repoOwner,
                repoName = snapshot.repoName,
                matchSource = snapshot.matchSource,
                matchConfidence = snapshot.matchConfidence,
                skipExpiresAt = snapshot.skipExpiresAt,
                lastReviewedAt = now,
            ),
        )
    }

    override suspend fun rescanSinglePackage(packageName: String): RepoMatchResult? {
        val candidate = scanner.snapshotSingle(packageName) ?: return null
        candidateSnapshot.update { it + (packageName to candidate) }
        val result = matchSingleCandidate(candidate)
        mergeResultIntoMatchSession(result)
        return result
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "ThrowsCount")
    private suspend fun matchSingleCandidate(candidate: ExternalAppCandidate): RepoMatchResult {
        val fingerprintHit =
            candidate.signingFingerprint?.let { fingerprint ->
                runCatching { signingFingerprintDao.lookup(fingerprint) }
                    .onFailure { Logger.d { "signing fingerprint lookup failed: ${it.message}" } }
                    .getOrNull()
                    ?.let { hit ->
                        RepoMatchSuggestion(
                            owner = hit.repoOwner,
                            repo = hit.repoName,
                            confidence = resolveFingerprintConfidence(candidate, hit.repoName),
                            source = RepoMatchSource.FINGERPRINT,
                        )
                    }
            }
        val fingerprintHits =
            fingerprintHit?.let { mapOf(candidate.packageName to it) } ?: emptyMap()
        val backendOutcome = networkHelper.matchExternalBatch(listOf(candidate), 0)
        backendOutcome.failure?.let { throw it }
        val backendResults = mapOf(candidate.packageName to backendOutcome.results[candidate.packageName].orEmpty())
        val tasks = networkHelper.prepareForgejoSearchTasks(listOf(candidate), fingerprintHits, backendResults)
        val forgejoHits =
            if (tasks.isEmpty()) {
                emptyList()
            } else {
                val outcome = networkHelper.searchForgejoTasks(tasks)
                outcome.failure?.let { throw it }
                outcome.hitsByPackage[candidate.packageName].orEmpty()
            }
        val bestConfidence =
            listOfNotNull(
                candidate.manifestHint?.confidence,
                fingerprintHit?.confidence,
                backendResults[candidate.packageName]?.maxOfOrNull { it.confidence },
                forgejoHits.maxOfOrNull { it.confidence },
            ).maxOrNull() ?: 0.0
        val starred =
            if (bestConfidence < ExternalImportNetworkHelper.FORGEJO_SEARCH_SKIP_THRESHOLD) {
                try {
                    starredRepository.getAllStarred().first()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.d { "starred fetch for single match failed: ${e.message}" }
                    emptyList()
                }
            } else {
                emptyList()
            }
        val suggestions =
            buildList {
                candidate.manifestHint?.let { hint ->
                    add(
                        RepoMatchSuggestion(
                            owner = hint.owner,
                            repo = hint.repo,
                            confidence = hint.confidence,
                            source = RepoMatchSource.MANIFEST,
                        ),
                    )
                }
                fingerprintHit?.let { add(it) }
                addAll(backendResults[candidate.packageName].orEmpty())
                addAll(forgejoHits)
                if (bestConfidence < ExternalImportNetworkHelper.FORGEJO_SEARCH_SKIP_THRESHOLD) {
                    addAll(starredMatches(candidate, starred))
                }
            }
        val deduped = mergeMatchSuggestions(candidate, suggestions)
        val result = RepoMatchResult(packageName = candidate.packageName, suggestions = deduped)
        return networkHelper.dropSuggestionsWithoutReleases(listOf(result)).firstOrNull() ?: result
    }

    private fun mergeResultIntoMatchSession(result: RepoMatchResult) {
        _matchSession.update { current ->
            if (current.candidates.none { it.packageName == result.packageName }) {
                current
            } else {
                val existingIndex = current.results.indexOfFirst { it.packageName == result.packageName }
                val updatedResults =
                    if (existingIndex >= 0) {
                        current.results.toMutableList().apply { set(existingIndex, result) }
                    } else {
                        current.results + result
                    }
                current.copy(results = updatedResults)
            }
        }
    }

    override suspend fun searchRepos(query: String): Result<List<RepoMatchSuggestion>> =
        networkHelper.searchRepos(query, userInitiated = false)

    override suspend fun searchRepos(
        query: String,
        userInitiated: Boolean,
    ): Result<List<RepoMatchSuggestion>> = networkHelper.searchRepos(query, userInitiated)

    override suspend fun syncSigningFingerprintSeed() {
        val lastSyncedAt = runCatching { ksafe.safeGet<Long?>(K_SIGNING_SEED_SYNCED_AT, null) }.getOrNull()
        if (lastSyncedAt != null && nowMillis() - lastSyncedAt < SIGNING_SEED_SYNC_INTERVAL_MS) return
        var rowsAdded = 0
        var fetched = false
        try {
            val lastObservedAt =
                runCatching { signingFingerprintDao.lastSyncTimestamp() }
                    .getOrNull()
            var cursor: String? = null
            var pages = 0
            paging@ while (pages < MAX_SEED_PAGES) {
                pages++
                val pageResult = networkHelper.getSigningSeedsPage(since = lastObservedAt, cursor = cursor, page = pages)
                val response =
                    pageResult.getOrElse { error ->
                        if (error is CancellationException) throw error
                        Logger.w(error) { "signing-seeds fetch failed on page $pages; aborting" }
                        break@paging
                    }
                fetched = true
                val rows =
                    response.rows.map { row ->
                        SigningFingerprintEntity(
                            fingerprint = row.fingerprint,
                            repoOwner = row.owner,
                            repoName = row.repo,
                            source = SEED_SOURCE_BACKEND,
                            observedAt = row.observedAt,
                        )
                    }
                if (rows.isNotEmpty()) {
                    runCatching { signingFingerprintDao.upsertAll(rows) }
                        .onSuccess { rowsAdded += rows.size }
                        .onFailure { e ->
                            if (e is CancellationException) throw e
                            Logger.w(e) { "signing-seeds upsert failed on page $pages; continuing" }
                        }
                }
                cursor = response.nextCursor ?: break@paging
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "signing-seeds sync aborted" }
        }
        if (fetched) ksafe.safePut(K_SIGNING_SEED_SYNCED_AT, nowMillis())
    }

    override suspend fun pruneExpiredSkips() {
        externalLinkDao.pruneExpiredSkips(nowMillis())
    }

    override suspend fun isPermissionGranted(): Boolean = scanner.isPermissionGranted()

    private suspend fun markInitialScanComplete() {
        ksafe.safePut(K_INITIAL_SCAN_AT, nowMillis())
    }

    private suspend fun migrateLegacyInitialScanFlag() {
        val existing = runCatching { ksafe.safeGet<Long?>(K_INITIAL_SCAN_AT, null) }.getOrNull()
        if (existing != null) return
        val legacyValue =
            runCatching {
                legacyDataStore.data.first()[longPreferencesKey("external_import_initial_scan_at")]
            }.getOrNull() ?: return
        val putOk = ksafe.safePut(K_INITIAL_SCAN_AT, legacyValue)
        if (!putOk) return
        val _ =
            runCatching {
                legacyDataStore.edit { it.remove(longPreferencesKey("external_import_initial_scan_at")) }
            }
    }

    private suspend fun hasPositiveEvidence(candidate: ExternalAppCandidate): Boolean {
        if (candidate.installerKind in TRUSTED_GITHUB_INSTALLERS) return true
        if (candidate.manifestHint != null) return true
        val fp = candidate.signingFingerprint ?: return false
        return runCatching { signingFingerprintDao.lookup(fp) != null }.getOrDefault(false)
    }

    private fun nowMillis(): Long = Clock.System.now().toEpochMilliseconds()

    private class MatchSessionHandle(
        val id: Long,
        val candidates: List<ExternalAppCandidate>,
        val job: Job,
        val completion: CompletableDeferred<List<RepoMatchResult>>,
        val retry: Channel<Unit>,
    )

    companion object {
        private const val K_INITIAL_SCAN_AT = "external_import_initial_scan_at"
        private const val K_SIGNING_SEED_SYNCED_AT = "signing_seed_synced_at"
        private const val SIGNING_SEED_SYNC_INTERVAL_MS = 24 * 60 * 60 * 1000L
        private const val SKIP_TTL_MILLIS: Long = 7L * 24 * 60 * 60 * 1000
        private const val MAX_SEED_PAGES = 50
        private const val SEED_SOURCE_BACKEND = "backend_seed"
        private const val WAKE_REASON_RETRY = "retry"

        private val TRUSTED_GITHUB_INSTALLERS =
            setOf(
                InstallerKind.STORE_OBTAINIUM,
                InstallerKind.STORE_FDROID,
            )
    }
}

private const val FINGERPRINT_CORROBORATED_CONFIDENCE = 0.92
private const val FINGERPRINT_UNCORROBORATED_CONFIDENCE = 0.65
private const val MIN_FINGERPRINT_TOKEN_LEN = 3
private val FINGERPRINT_TOKEN_SPLIT = Regex("""[^a-z0-9]+""")
private val FINGERPRINT_CAMEL_BOUNDARY = Regex("""(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])""")

private val FINGERPRINT_NAME_STOP_WORDS =
    setOf(
        "app",
        "android",
        "client",
        "mobile",
        "pro",
        "plus",
        "lite",
        "free",
        "foss",
        "libre",
        "oss",
        "release",
        "debug",
        "beta",
        "nightly",
        "github",
        "fdroid",
        "store",
        "fork",
        "mod",
        "official",
        "gh",
        "dev",
        "org",
        "com",
        "net",
        "io",
        "me",
        "kt",
        "kmp",
        "compose",
    )

internal fun resolveFingerprintConfidence(
    candidate: ExternalAppCandidate,
    repoName: String,
): Double {
    val repoTokens = extractFingerprintNameTokens(repoName)
    val candidateTokens =
        extractFingerprintNameTokens(candidate.appLabel) +
            extractFingerprintNameTokens(candidate.packageName)
    val corroborated = repoTokens.any { it in candidateTokens }
    return if (corroborated) {
        FINGERPRINT_CORROBORATED_CONFIDENCE
    } else {
        FINGERPRINT_UNCORROBORATED_CONFIDENCE
    }
}

private fun extractFingerprintNameTokens(raw: String): Set<String> {
    val result = LinkedHashSet<String>()
    val lowerParts = raw.lowercase().split(FINGERPRINT_TOKEN_SPLIT)
    val camelParts = raw.replace(FINGERPRINT_CAMEL_BOUNDARY, " ").lowercase().split(FINGERPRINT_TOKEN_SPLIT)
    for (part in lowerParts + camelParts) {
        if (part.length >= MIN_FINGERPRINT_TOKEN_LEN && part !in FINGERPRINT_NAME_STOP_WORDS) {
            result += part
        }
    }
    return result
}
