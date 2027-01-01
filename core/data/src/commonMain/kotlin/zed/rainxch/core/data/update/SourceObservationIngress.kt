package zed.rainxch.core.data.update

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.network.BackgroundRequest
import zed.rainxch.core.data.scheduling.MonotonicClock
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.RepoWindowTarget
import zed.rainxch.core.data.scheduling.UpdateEgress
import zed.rainxch.core.data.scheduling.UpdateWindowFetcher
import zed.rainxch.core.data.scheduling.WindowFetchResult
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import zed.rainxch.core.domain.scheduling.UserRetry
import zed.rainxch.core.domain.scheduling.userRetryIf
import zed.rainxch.core.domain.update.IngressGate
import zed.rainxch.core.domain.update.ObservationBatch
import zed.rainxch.core.domain.update.ObservationFetchOptions
import zed.rainxch.core.domain.update.ObservationFetchOutcome
import zed.rainxch.core.domain.update.RawWindowInput
import zed.rainxch.core.domain.update.ReleaseObservationPort
import zed.rainxch.core.domain.update.RepoObservationTarget
import zed.rainxch.core.domain.update.SourceContractProfile
import zed.rainxch.core.domain.update.SourceKind
import zed.rainxch.core.domain.update.toRawReleaseEntry
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException

internal data class WindowFlightKey(
    val sourceKind: SourceKind,
    val host: String,
    val owner: String,
    val repo: String,
    val credentialGroup: String,
    val allowAnonGithubDirect: Boolean,
    val networkGeneration: Long,
    val directGithubOnly: Boolean = false,
)

// Single-flight network observation gateway with 15s monotonic TTL cache and dynamic waiter
// escalation. Cancelling one waiter never cancels peers sharing the same in-flight repo fetch;
// only when the last waiter leaves is the underlying gateway lease cancelled.
internal class SourceObservationIngress(
    private val windowFetcher: UpdateWindowFetcher,
    private val gateway: NetworkGateway?,
    private val monotonicClock: MonotonicClock,
    private val appScope: CoroutineScope,
    private val ttlMs: Long = DEFAULT_TTL_MS,
) : ReleaseObservationPort {
    private val mutex = Mutex()
    private val inFlight = LinkedHashMap<WindowFlightKey, FlightEntry>()
    private val cache = LinkedHashMap<WindowFlightKey, CachedBatch>()
    private val batchSeq = AtomicLong(0L)

    override suspend fun fetchWindow(
        target: RepoObservationTarget,
        options: ObservationFetchOptions,
    ): ObservationFetchOutcome =
        fetchWindowWithContext(
            target = target,
            options = options,
            operationId = "obs-${batchSeq.incrementAndGet()}",
            parentOperationId = null,
            demandProvider = null,
            userInitiatedProvider = null,
        )

    @Suppress("LongParameterList")
    suspend fun fetchWindowWithContext(
        target: RepoObservationTarget,
        options: ObservationFetchOptions,
        operationId: String,
        parentOperationId: String?,
        demandProvider: (() -> TaskDemand)?,
        userInitiatedProvider: (() -> Boolean)?,
    ): ObservationFetchOutcome {
        val key = buildFlightKey(target, gateway)
        val cached = lookupFreshCache(key, options)
        if (cached != null) {
            val proceed = options.beforeNetwork?.invoke() ?: true
            return if (proceed) ObservationFetchOutcome.Success(cached) else ObservationFetchOutcome.Skipped
        }
        val waiter =
            WaiterHandle(
                demandProvider = demandProvider ?: { options.demand },
                userInitiatedProvider = userInitiatedProvider ?: { options.userInitiated },
                residency = options.residency,
                onWait = options.onWait,
                onGranted = options.onGranted,
                beforeNetwork = options.beforeNetwork,
            )
        val join = joinOrStartFlight(key, target, waiter, operationId, parentOperationId)
        if (join.escalated) {
            gateway?.reevaluateWaiters()
        }
        return awaitFlight(key, join.flight, waiter)
    }

    override fun admitMemoryReleases(
        releases: List<GithubRelease>,
        sourceProfile: SourceContractProfile,
        observedAtMonotonicMs: Long,
    ): ObservationBatch? {
        val nowMs = if (observedAtMonotonicMs > 0L) observedAtMonotonicMs else monotonicClock.nowMs()
        val raw =
            RawWindowInput(
                batchId = "mem-${batchSeq.incrementAndGet()}",
                observedAtMonotonicMs = nowMs,
                sourceProfile = sourceProfile,
                rawReleases = releases.map { it.toRawReleaseEntry() },
            )
        return IngressGate.admit(raw)
    }

    private suspend fun lookupFreshCache(
        key: WindowFlightKey,
        options: ObservationFetchOptions,
    ): ObservationBatch? {
        if (options.userInitiated || options.bypassCache || ttlMs <= 0L) return null
        val nowMs = monotonicClock.nowMs()
        return mutex.withLock {
            val entry = cache[key]
            if (entry != null && nowMs - entry.storedAtMs < ttlMs) {
                entry.batch
            } else {
                if (entry != null) cache.remove(key)
                null
            }
        }
    }

    private suspend fun joinOrStartFlight(
        key: WindowFlightKey,
        target: RepoObservationTarget,
        waiter: WaiterHandle,
        operationId: String,
        parentOperationId: String?,
    ): JoinResult {
        var flightToStart: FlightEntry? = null
        val join =
            mutex.withLock {
                val existing = inFlight[key]
                if (existing != null) {
                    val escalated = existing.addWaiter(waiter)
                    JoinResult(flight = existing, escalated = escalated)
                } else {
                    val created = FlightEntry(key = key)
                    created.addWaiter(waiter)
                    created.job = launchFlightJob(key, target, created, operationId, parentOperationId)
                    inFlight[key] = created
                    flightToStart = created
                    JoinResult(flight = created, escalated = false)
                }
            }
        flightToStart?.job?.start()
        return join
    }

    // The flight outlives its first caller in appScope, so it takes the marks of that caller along.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun launchFlightJob(
        key: WindowFlightKey,
        target: RepoObservationTarget,
        flight: FlightEntry,
        operationId: String,
        parentOperationId: String?,
    ): Job {
        val marks =
            BackgroundRequest { flight.computeDemand() != TaskDemand.ForegroundNeeded } +
                userRetryIf(currentCoroutineContext()[UserRetry] != null)
        return appScope.launch(marks, start = CoroutineStart.LAZY) {
            try {
                val outcome = executeFlight(key, target, flight, operationId, parentOperationId)
                flight.completion.complete(outcome)
            } catch (e: CancellationException) {
                flight.completion.cancel(e)
                throw e
            } catch (e: Exception) {
                flight.completion.complete(
                    ObservationFetchOutcome.Failed(
                        TaskFailure(FailureCode.Unexpected, detail = e::class.simpleName),
                    ),
                )
            } finally {
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (inFlight[key] === flight) {
                            inFlight.remove(key)
                        }
                    }
                }
            }
        }
    }

    private suspend fun executeFlight(
        key: WindowFlightKey,
        target: RepoObservationTarget,
        flight: FlightEntry,
        operationId: String,
        parentOperationId: String?,
    ): ObservationFetchOutcome {
        val attemptContext =
            NetworkAttemptContext(
                operationId = operationId,
                owner = NETWORK_OWNER,
                attemptId = "window",
                parentOperationId = parentOperationId,
                demand = flight.currentDemand,
                userInitiated = flight.currentUserInitiated,
                userTappedRetry = currentCoroutineContext()[UserRetry] != null,
                demandProvider = { flight.computeDemand() },
                userInitiatedProvider = { flight.computeUserInitiated() },
                residency = flight.currentResidency,
                residencyProvider = { flight.currentResidency },
            )
        val result =
            windowFetcher.fetchRawWindowWithCallbacks(
                target =
                    RepoWindowTarget(
                        sourceHost = target.sourceHost,
                        owner = target.owner,
                        repo = target.repo,
                        allowAnonGithubDirect = target.allowAnonGithubDirect,
                        directGithubOnly = target.directGithubOnly,
                    ),
                context = attemptContext,
                onWait = { reason -> flight.notifyWait(reason) },
                onGranted = { flight.notifyGranted() },
                beforeNetwork = { flight.anyWaiterWantsNetwork() },
            )
        return settleFetchResult(key, target, result)
    }

    private suspend fun settleFetchResult(
        key: WindowFlightKey,
        target: RepoObservationTarget,
        result: WindowFetchResult,
    ): ObservationFetchOutcome =
        when (result) {
            is WindowFetchResult.Releases -> {
                val nowMs = monotonicClock.nowMs()
                val profile = profileFor(result.sourceKind, result.sourceHost ?: target.sourceHost)
                val admitted =
                    IngressGate.admit(
                        RawWindowInput(
                            batchId = "net-${batchSeq.incrementAndGet()}",
                            observedAtMonotonicMs = nowMs,
                            sourceProfile = profile,
                            rawReleases = result.releases.map { it.toRawReleaseEntry() },
                        ),
                    )
                if (admitted == null) {
                    ObservationFetchOutcome.Failed(
                        TaskFailure(FailureCode.Unexpected, detail = "ingressContractRejected"),
                    )
                } else {
                    storeInCache(key, admitted, nowMs)
                    ObservationFetchOutcome.Success(admitted)
                }
            }

            WindowFetchResult.CheckDisabled -> {
                ObservationFetchOutcome.Skipped
            }

            is WindowFetchResult.TerminalFailure -> {
                ObservationFetchOutcome.Failed(result.failure)
            }
        }

    private suspend fun storeInCache(
        key: WindowFlightKey,
        batch: ObservationBatch,
        nowMs: Long,
    ) {
        if (ttlMs <= 0L) return
        mutex.withLock {
            cache[key] = CachedBatch(batch = batch, storedAtMs = nowMs)
            if (cache.size > MAX_CACHE_ENTRIES) {
                val expired = cache.entries.filter { nowMs - it.value.storedAtMs >= ttlMs }.map { it.key }
                expired.forEach { cache.remove(it) }
                while (cache.size > MAX_CACHE_ENTRIES) {
                    val eldest = cache.entries.firstOrNull()?.key ?: break
                    cache.remove(eldest)
                }
            }
        }
    }

    private suspend fun awaitFlight(
        key: WindowFlightKey,
        flight: FlightEntry,
        waiter: WaiterHandle,
    ): ObservationFetchOutcome =
        try {
            flight.completion.await()
        } finally {
            withContext(NonCancellable) {
                var jobToCancel: Job? = null
                mutex.withLock {
                    val emptyAfterDetach = flight.removeWaiter(waiter)
                    if (emptyAfterDetach && flight.completion.isActive) {
                        if (inFlight[key] === flight) {
                            inFlight.remove(key)
                        }
                        jobToCancel = flight.job
                    }
                }
                jobToCancel?.cancel()
            }
        }

    companion object {
        const val DEFAULT_TTL_MS: Long = 15_000L
        private const val MAX_CACHE_ENTRIES: Int = 128
        private const val NETWORK_OWNER: String = "UpdateTasks"
    }
}

private fun buildFlightKey(
    target: RepoObservationTarget,
    gateway: NetworkGateway?,
): WindowFlightKey {
    val normalizedHost =
        target.sourceHost
            ?.trim()
            ?.lowercase()
            ?.takeIf { it.isNotEmpty() }
    val sourceKind = if (normalizedHost != null) SourceKind.FORGEJO else SourceKind.GITHUB_DIRECT
    val host = normalizedHost ?: UpdateEgress.GITHUB_HOST
    val credentialGroup =
        if (normalizedHost != null) {
            gateway?.forgejoCredentialGroup(normalizedHost) ?: "forgejo:$normalizedHost:anon"
        } else {
            gateway?.githubCredentialGroup() ?: "github-core:anon"
        }
    val isAnon = credentialGroup.endsWith(":anon")
    return WindowFlightKey(
        sourceKind = sourceKind,
        host = host,
        owner = target.owner.trim().lowercase(),
        repo = target.repo.trim().lowercase(),
        credentialGroup = credentialGroup,
        allowAnonGithubDirect = normalizedHost == null && (!isAnon || target.allowAnonGithubDirect),
        networkGeneration = gateway?.networkGeneration ?: 0L,
        directGithubOnly = normalizedHost == null && target.directGithubOnly,
    )
}

private fun profileFor(
    kind: SourceKind,
    host: String?,
): SourceContractProfile =
    when (kind) {
        SourceKind.GITHUB_DIRECT -> SourceContractProfile.githubDirect()
        SourceKind.KOMI_BACKEND -> SourceContractProfile.komiBackend(host ?: UpdateEgress.BACKEND_HOST)
        SourceKind.FORGEJO -> SourceContractProfile.forgejo(host.orEmpty())
        SourceKind.JS_DYNAMIC -> SourceContractProfile.jsDynamic(host ?: "js")
    }

private data class CachedBatch(
    val batch: ObservationBatch,
    val storedAtMs: Long,
)

private data class JoinResult(
    val flight: FlightEntry,
    val escalated: Boolean,
)

private class WaiterHandle(
    val demandProvider: () -> TaskDemand,
    val userInitiatedProvider: () -> Boolean,
    val residency: RequestResidency,
    val onWait: ((TaskWaitReason) -> Unit)?,
    val onGranted: (() -> Unit)?,
    val beforeNetwork: (suspend () -> Boolean)?,
)

private class FlightEntry(
    val key: WindowFlightKey,
) {
    private val waitersLock = Any()
    private val waiters = LinkedHashSet<WaiterHandle>()
    val completion: CompletableDeferred<ObservationFetchOutcome> = CompletableDeferred()
    lateinit var job: Job

    @Volatile
    var currentDemand: TaskDemand = TaskDemand.SpareCapacityOnly
        private set

    @Volatile
    var currentUserInitiated: Boolean = false
        private set

    @Volatile
    var currentResidency: RequestResidency = RequestResidency.BackgroundResident
        private set

    fun addWaiter(waiter: WaiterHandle): Boolean =
        synchronized(waitersLock) {
            val prevDemand = currentDemand
            val prevUserInitiated = currentUserInitiated
            val prevResidency = currentResidency
            val hadWaiters = waiters.isNotEmpty()
            waiters.add(waiter)
            recomputeLocked()
            hadWaiters &&
                (
                    currentDemand.priority > prevDemand.priority ||
                        (!prevUserInitiated && currentUserInitiated) ||
                        (prevResidency is RequestResidency.SceneBound && currentResidency is RequestResidency.BackgroundResident)
                )
        }

    fun removeWaiter(waiter: WaiterHandle): Boolean =
        synchronized(waitersLock) {
            waiters.remove(waiter)
            if (waiters.isNotEmpty()) {
                recomputeLocked()
                false
            } else {
                true
            }
        }

    fun computeDemand(): TaskDemand =
        synchronized(waitersLock) {
            waiters.map { it.demandProvider() }.maxByOrNull { it.priority } ?: currentDemand
        }

    fun computeUserInitiated(): Boolean =
        synchronized(waitersLock) {
            if (waiters.isEmpty()) currentUserInitiated else waiters.any { it.userInitiatedProvider() }
        }

    fun notifyWait(reason: TaskWaitReason) {
        val snapshot = synchronized(waitersLock) { waiters.toList() }
        snapshot.forEach { it.onWait?.invoke(reason) }
    }

    fun notifyGranted() {
        val snapshot = synchronized(waitersLock) { waiters.toList() }
        snapshot.forEach { it.onGranted?.invoke() }
    }

    suspend fun anyWaiterWantsNetwork(): Boolean {
        val snapshot = synchronized(waitersLock) { waiters.toList() }
        return snapshot.any { waiter -> waiter.beforeNetwork?.invoke() ?: true }
    }

    private fun recomputeLocked() {
        currentDemand = waiters.map { it.demandProvider() }.maxByOrNull { it.priority } ?: TaskDemand.SpareCapacityOnly
        currentUserInitiated = waiters.any { it.userInitiatedProvider() }
        currentResidency = mergeResidency(waiters.map { it.residency })
    }

    private fun mergeResidency(residencies: List<RequestResidency>): RequestResidency {
        val allSceneBound = residencies.isNotEmpty() && residencies.all { it is RequestResidency.SceneBound }
        val distinctTickets =
            if (allSceneBound) {
                residencies.filterIsInstance<RequestResidency.SceneBound>().map { it.ticket }.distinct()
            } else {
                emptyList()
            }
        return if (distinctTickets.size == 1) {
            RequestResidency.SceneBound(distinctTickets.single())
        } else {
            RequestResidency.BackgroundResident
        }
    }
}
