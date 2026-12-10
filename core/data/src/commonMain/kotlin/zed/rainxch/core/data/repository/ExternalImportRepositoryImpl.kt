package zed.rainxch.core.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import co.touchlab.kermit.Logger
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import zed.rainxch.core.data.local.db.dao.ExternalLinkDao
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.dao.SigningFingerprintDao
import zed.rainxch.core.data.local.db.entities.ExternalLinkEntity
import zed.rainxch.core.data.local.db.entities.SigningFingerprintEntity
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ExternalMatchApi
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.secure.safeGet
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.ExternalAppScanner
import zed.rainxch.core.domain.system.ExternalDecisionSnapshot
import zed.rainxch.core.domain.system.ExternalLinkState
import zed.rainxch.core.domain.system.InstallerKind
import zed.rainxch.core.domain.system.RepoMatchResult
import zed.rainxch.core.domain.system.RepoMatchSource
import zed.rainxch.core.domain.system.RepoMatchSuggestion
import zed.rainxch.core.domain.system.ScanResult
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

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
    gateway: NetworkGateway? = null,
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
        // Apps already tracked by the store are not link candidates — offering them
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

    override suspend fun resolveMatches(candidates: List<ExternalAppCandidate>): List<RepoMatchResult> {
        if (candidates.isEmpty()) return emptyList()

        val fingerprintHits = mutableMapOf<String, RepoMatchSuggestion>()
        candidates.forEach { candidate ->
            val fp = candidate.signingFingerprint ?: return@forEach
            val hit =
                runCatching { signingFingerprintDao.lookup(fp) }
                    .onFailure { Logger.d { "signing fingerprint lookup failed: ${it.message}" } }
                    .getOrNull() ?: return@forEach
            fingerprintHits[candidate.packageName] =
                RepoMatchSuggestion(
                    owner = hit.repoOwner,
                    repo = hit.repoName,
                    confidence = FINGERPRINT_CONFIDENCE,
                    source = RepoMatchSource.FINGERPRINT,
                )
        }

        val backendResults = networkHelper.matchExternalBatches(candidates)
        val forgejoHits = networkHelper.searchForgejoCandidates(candidates, fingerprintHits, backendResults)

        fun bestConfidence(candidate: ExternalAppCandidate): Double =
            listOfNotNull(
                candidate.manifestHint?.confidence,
                fingerprintHits[candidate.packageName]?.confidence,
                backendResults[candidate.packageName]?.maxOfOrNull { it.confidence },
                forgejoHits[candidate.packageName]?.maxOfOrNull { it.confidence },
            ).maxOrNull() ?: 0.0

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

        val rawResults =
            candidates.map { candidate ->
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
                // Sort before dedupe so the highest-confidence entry survives when the
                // same repo is surfaced by more than one source (e.g. backend + starred).
                val deduped =
                    suggestions
                        .sortedByDescending { it.confidence }
                        .distinctBy { networkHelper.suggestionKey(it) }

                RepoMatchResult(packageName = candidate.packageName, suggestions = deduped)
            }

        return networkHelper.dropSuggestionsWithoutReleases(rawResults)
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
        return resolveMatches(listOf(candidate)).firstOrNull()
    }

    override suspend fun searchRepos(query: String): Result<List<RepoMatchSuggestion>> = networkHelper.searchRepos(query)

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

    companion object {
        private const val K_INITIAL_SCAN_AT = "external_import_initial_scan_at"
        private const val K_SIGNING_SEED_SYNCED_AT = "signing_seed_synced_at"
        private const val SIGNING_SEED_SYNC_INTERVAL_MS = 24 * 60 * 60 * 1000L
        private const val SKIP_TTL_MILLIS: Long = 7L * 24 * 60 * 60 * 1000
        private const val FINGERPRINT_CONFIDENCE = 0.92
        private const val MAX_SEED_PAGES = 50
        private const val SEED_SOURCE_BACKEND = "backend_seed"

        private val TRUSTED_GITHUB_INSTALLERS =
            setOf(
                InstallerKind.STORE_OBTAINIUM,
                InstallerKind.STORE_FDROID,
            )
    }
}
