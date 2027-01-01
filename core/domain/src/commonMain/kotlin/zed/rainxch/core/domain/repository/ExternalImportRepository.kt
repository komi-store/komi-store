package zed.rainxch.core.domain.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.ExternalDecisionSnapshot
import zed.rainxch.core.domain.system.RepoMatchResult
import zed.rainxch.core.domain.system.ScanResult

enum class ExternalMatchSessionStatus {
    IDLE,
    RUNNING,
    WAITING_FOR_NETWORK,
    COMPLETED,
    CLOSED,
}

data class ExternalMatchSession(
    val sessionId: Long = 0L,
    val status: ExternalMatchSessionStatus = ExternalMatchSessionStatus.IDLE,
    val candidates: List<ExternalAppCandidate> = emptyList(),
    val results: List<RepoMatchResult> = emptyList(),
    val pendingPackageNames: Set<String> = emptySet(),
    val failureCode: FailureCode? = null,
) {
    val isActive: Boolean
        get() = status == ExternalMatchSessionStatus.RUNNING || status == ExternalMatchSessionStatus.WAITING_FOR_NETWORK

    val isWaitingForNetwork: Boolean
        get() = status == ExternalMatchSessionStatus.WAITING_FOR_NETWORK
}

private val idleExternalMatchSession = MutableStateFlow(ExternalMatchSession()).asStateFlow()

interface ExternalImportRepository {
    // Session state for the resident appScope matcher. Legacy implementations keep the old
    // resolveMatches entry point and get a default session view; the production implementation
    // publishes partial results/resident state here so the UI can resume instead of seeing [].
    val matchSession: StateFlow<ExternalMatchSession>
        get() = idleExternalMatchSession

    fun pendingCandidatesFlow(): Flow<List<ExternalAppCandidate>>

    fun pendingCandidateCountFlow(): Flow<Int>

    suspend fun scheduleInitialScanIfNeeded()

    suspend fun runFullScan(includeUnverified: Boolean = false): ScanResult

    suspend fun runDeltaScan(changedPackageNames: Set<String>): ScanResult

    // Legacy UI entry point. It delegates to the resident session entry point; a legacy
    // implementation that only overrides this method still works because startMatchSession's
    // default below delegates back to it.
    suspend fun resolveMatches(candidates: List<ExternalAppCandidate>): List<RepoMatchResult> = startMatchSession(candidates)

    // Starts (or reuses an active session for) the resident matching session and awaits its
    // Completed/Closed state. Defaults preserve source compatibility for legacy implementations.
    suspend fun startMatchSession(candidates: List<ExternalAppCandidate>): List<RepoMatchResult> = resolveMatches(candidates)

    // Wakes a parked session to retry only the unfinished batches/tasks from its cached state.
    suspend fun retryMatchSession() {}

    // Explicitly closes the import flow and settles/cancels the resident session.
    suspend fun closeMatchSession() {}

    suspend fun linkManually(
        packageName: String,
        owner: String,
        repo: String,
        source: String,
    ): Result<Unit>

    suspend fun skipPackage(
        packageName: String,
        neverAsk: Boolean = false,
    )

    suspend fun markRemoved(packageName: String)

    suspend fun unlink(packageName: String)

    suspend fun snapshotDecision(packageName: String): ExternalDecisionSnapshot?

    suspend fun restoreDecision(snapshot: ExternalDecisionSnapshot)

    suspend fun rescanSinglePackage(packageName: String): RepoMatchResult?

    // The app as a scan sees it, with its signing key and the repo its manifest names.
    suspend fun candidateFor(packageName: String): ExternalAppCandidate?

    suspend fun searchRepos(query: String): Result<List<zed.rainxch.core.domain.system.RepoMatchSuggestion>>

    suspend fun searchRepos(
        query: String,
        userInitiated: Boolean,
    ): Result<List<zed.rainxch.core.domain.system.RepoMatchSuggestion>> = searchRepos(query)

    suspend fun syncSigningFingerprintSeed()

    suspend fun pruneExpiredSkips()

    suspend fun isPermissionGranted(): Boolean
}
