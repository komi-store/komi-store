package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.PackageCheckResult
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskHandle
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.TaskStage
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import zed.rainxch.core.domain.scheduling.UpdateSummary
import kotlin.time.TimeSource

// Runs a single checkAll round using per-source lazy-pull backpressure: targets stay in light
// source buckets (0 coroutines, 0 queue slots) and saturated sources pause pulling while idle
// channels and js:* dynamic sources immediately backfill available global slots.
@Suppress("TooManyFunctions")
internal class CheckAllRunner(
    private val inFlightCapProvider: () -> Int,
    private val zeroProgressTimeoutMs: Long,
    private val enabledPackages: suspend () -> List<PackageTarget>,
    private val reporter: DiagnosticReporter,
    private val sourceEffectiveCap: (String) -> Int = { Int.MAX_VALUE },
    private val isTargetFrozen: (PackageTarget) -> Boolean = { false },
    private val gateway: NetworkGateway? = null,
    private val isSourceSuspended: (String) -> Boolean = { key -> gateway?.isSourceSuspended(key) == true },
) {
    internal var beforeRefreshGateHook: (suspend () -> Unit)? = null
    internal var afterRefreshGateClosedHook: (suspend () -> Unit)? = null
    internal var afterParkSubscriptionHook: (suspend () -> Unit)? = null
    constructor(
        inFlightCap: Int,
        zeroProgressTimeoutMs: Long,
        enabledPackages: suspend () -> List<PackageTarget>,
        reporter: DiagnosticReporter,
    ) : this(
        inFlightCapProvider = { inFlightCap },
        zeroProgressTimeoutMs = zeroProgressTimeoutMs,
        enabledPackages = enabledPackages,
        reporter = reporter,
    )

    @Suppress("ReturnCount", "LongParameterList")
    suspend fun run(
        operationId: String,
        isStopRequested: () -> Boolean,
        refreshPackagesSignal: Channel<Unit>,
        onStageChange: suspend (TaskStage) -> Unit,
        registerChild: suspend (target: PackageTarget, isUserRetry: Boolean) -> TaskHandle<UpdateCheckResult>,
        closeRefreshGate: suspend () -> Boolean = { false },
        isUserInitiated: () -> Boolean = { false },
    ): TaskOutcome<UpdateSummary> {
        val ctx =
            RunContext(
                operationId = operationId,
                isStopRequested = isStopRequested,
                refreshPackagesSignal = refreshPackagesSignal,
                onStageChange = onStageChange,
                closeRefreshGate = closeRefreshGate,
                registerChild = registerChild,
                gateway = gateway,
                isUserInitiated = isUserInitiated,
                isSourceSuspended = isSourceSuspended,
            )
        val state = RunState(currentCoroutineContext()[Job])
        try {
            state.enqueueDelta(enabledPackages())
            if (state.scheduledPackages.isNotEmpty()) {
                ctx.onStageChange(TaskStage.Running(0, state.scheduledPackages.size))
                refillWindow(state, ctx)
                if (state.activeHandles.isNotEmpty()) armWatchdog(state)
            }

            while (true) {
                driveSelectLoop(state, ctx)?.let { return it }
                beforeRefreshGateHook?.invoke()
                if (!ctx.closeRefreshGate()) {
                    afterRefreshGateClosedHook?.invoke()
                    break
                }
                state.enqueueDelta(enabledPackages())
                ctx.onStageChange(TaskStage.Running(state.resultsByPackage.size, state.scheduledPackages.size))
                refillWindow(state, ctx)
            }

            val ordered = state.scheduledPackages.mapNotNull { state.resultsByPackage[it] }
            return TaskOutcome.Completed(UpdateSummary(ordered))
        } finally {
            state.closeAndDetach()
        }
    }

    @Suppress("ReturnCount", "NestedBlockDepth")
    private suspend fun driveSelectLoop(
        state: RunState,
        ctx: RunContext,
    ): TaskOutcome<UpdateSummary>? {
        while (true) {
            if (ctx.isStopRequested()) return TaskOutcome.Cancelled
            state.syncNetworkRound(ctx.gateway?.networkGeneration ?: 0L)
            drainRefreshSignals(state, ctx)
            if (state.activeHandles.isEmpty()) {
                if (!state.hasPendingTargets()) return null
                if (ctx.gateway == null) {
                    refillWindow(state, ctx)
                    if (state.activeHandles.isEmpty()) return null
                } else {
                    handleGatewayIdle(state, ctx)
                    if (state.activeHandles.isEmpty()) {
                        if (!state.hasPendingTargets()) return null
                        continue
                    }
                }
            }
            if (state.watchdogJob?.isActive != true) armWatchdog(state)

            val event =
                select<LoopEvent> {
                    state.completedEvents.onReceive { LoopEvent.PackageDone(it) }
                    ctx.refreshPackagesSignal.onReceive { LoopEvent.RefreshPackages }
                    state.watchdogExpired.onReceive { LoopEvent.WatchdogExpired(it) }
                }
            handleLoopEvent(event, state, ctx)?.let { return it }
        }
    }

    // Zero-slot park: when no source can admit and there is no active work, wait for gateway
    // availability or a refresh join instead of draining the remaining buckets into FailFast.
    @Suppress("ReturnCount")
    private suspend fun handleGatewayIdle(
        state: RunState,
        ctx: RunContext,
    ) {
        val gateway = ctx.gateway ?: return
        if (state.allPendingTargetsFrozen(isTargetFrozen)) {
            parkUntilWake(state, ctx, TaskWaitReason.WaitingSlot)
            return
        }
        val allBlocked = state.allPendingBucketsBlocked(::effectiveCapOf)
        if (!allBlocked) {
            refillWindow(state, ctx)
            if (state.activeHandles.isNotEmpty()) {
                ctx.onStageChange(TaskStage.Running(state.resultsByPackage.size, state.scheduledPackages.size))
            } else if (state.hasPendingTargets()) {
                parkUntilWake(state, ctx, TaskWaitReason.WaitingCooldown)
            }
            return
        }
        val shouldPark = gateway.isOfflineSuspended() || !state.hasCompletedPackage()
        if (!shouldPark) {
            failBlockedTargets(state, ctx, ctx.isSourceSuspended)
            ctx.onStageChange(TaskStage.Running(state.resultsByPackage.size, state.scheduledPackages.size))
            if (!state.hasPendingTargets()) return
            refillWindow(state, ctx)
            if (state.activeHandles.isNotEmpty()) return
            if (state.hasPendingTargets()) parkUntilWake(state, ctx, TaskWaitReason.WaitingCooldown)
            return
        }
        state.requeueRetryableEarlyFailures(
            effectiveCapOf = ::effectiveCapOf,
            retryableCodes = RETRYABLE_FAILURE_CODES,
        )
        refillWindow(state, ctx)
        if (state.activeHandles.isNotEmpty()) {
            ctx.onStageChange(TaskStage.Running(state.resultsByPackage.size, state.scheduledPackages.size))
            return
        }
        parkUntilWake(state, ctx, TaskWaitReason.WaitingCooldown)
    }

    private fun failBlockedTargets(
        state: RunState,
        ctx: RunContext,
        shouldFail: (String) -> Boolean,
    ) {
        val drainedBySource =
            state.drainSuspendedBlockedBuckets(
                effectiveCapOf = ::effectiveCapOf,
                isSourceSuspended = shouldFail,
                failureFor = { sourceKey, packageName ->
                    state.requeuedFailure(packageName) ?: TaskFailure(blockedCodeOf(sourceKey, ctx))
                },
            )
        drainedBySource.forEach { (sourceKey, drainedCount) ->
            reporter.report(
                SchedulingFallbackEvent(
                    fallbackKind = "SuspendedSourceTailDrained",
                    severity = DiagnosticSeverity.WARN,
                    stage = "check-all-drain",
                    host = GatewayNetworkRunner.sanitizeDiagnosticHost(sourceKey),
                    operationId = ctx.operationId,
                    taskKey = CHECK_ALL_TASK_KEY,
                    detailCode = blockedCodeOf(sourceKey, ctx).wireName,
                    outcome = "failed",
                    extraData = mapOf("drainedCount" to drainedCount.toString()),
                ),
            )
        }
    }

    private fun blockedCodeOf(
        sourceKey: String,
        ctx: RunContext,
    ): FailureCode =
        if (ctx.gateway?.isOfflineSuspended() == true || ctx.isSourceSuspended(sourceKey)) {
            FailureCode.NetworkUnreachable
        } else {
            FailureCode.CooldownActive
        }

    @Suppress("LongMethod")
    private suspend fun parkUntilWake(
        state: RunState,
        ctx: RunContext,
        reason: TaskWaitReason,
    ) {
        state.watchdogJob?.cancel()
        state.watchdogJob = null
        val gateway = ctx.gateway ?: return
        coroutineScope {
            val availability = Channel<Unit>(Channel.CONFLATED)
            val subscription =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    gateway.availabilitySignals.collect { availability.trySend(Unit) }
                }
            val patienceEnded = Channel<Unit>(Channel.CONFLATED)
            val patience =
                launch {
                    delay(USER_PARK_LIMIT_MS)
                    patienceEnded.trySend(Unit)
                }
            try {
                ctx.onStageChange(TaskStage.Queued(reason))
                afterParkSubscriptionHook?.invoke()
                if (parkShouldReturnImmediately(state, ctx, reason)) return@coroutineScope
                reporter.report(
                    SchedulingFallbackEvent(
                        fallbackKind = "CheckAllParked",
                        severity = DiagnosticSeverity.INFO,
                        stage = "check-all-park",
                        operationId = ctx.operationId,
                        taskKey = CHECK_ALL_TASK_KEY,
                        detailCode = reason.wireName,
                        outcome = "parked",
                        extraData =
                            mapOf(
                                "pendingCount" to state.pendingTargetCount().toString(),
                                "blockedSources" to
                                    state
                                        .blockedPendingSourceKeys(::effectiveCapOf)
                                        .joinToString(",") { GatewayNetworkRunner.sanitizeDiagnosticHost(it) },
                                "networkGen" to gateway.networkGeneration.toString(),
                            ),
                    ),
                )
                val parkedAt = TimeSource.Monotonic.markNow()
                val parkEnd = awaitParkEnd(state, ctx, reason, availability, patienceEnded)
                reporter.report(
                    SchedulingFallbackEvent(
                        fallbackKind = "CheckAllResumed",
                        severity = DiagnosticSeverity.INFO,
                        stage = "check-all-park",
                        operationId = ctx.operationId,
                        taskKey = CHECK_ALL_TASK_KEY,
                        detailCode = parkEnd.wireName,
                        outcome = "resumed",
                        extraData =
                            mapOf(
                                "parkedMs" to parkedAt.elapsedNow().inWholeMilliseconds.toString(),
                                "networkGen" to gateway.networkGeneration.toString(),
                            ),
                    ),
                )
                if (parkEnd == ParkEnd.Refresh) {
                    state.beginNewRound()
                    state.enqueueDelta(enabledPackages())
                } else if (parkEnd == ParkEnd.PatienceEnded) {
                    failBlockedTargets(state, ctx, shouldFail = { true })
                }
            } finally {
                subscription.cancel()
                patience.cancel()
            }
        }
    }

    // Background runs may wait for the network as long as it takes. A person who pulled to refresh gets an answer.
    private suspend fun awaitParkEnd(
        state: RunState,
        ctx: RunContext,
        reason: TaskWaitReason,
        availability: Channel<Unit>,
        patienceEnded: Channel<Unit>,
    ): ParkEnd {
        while (true) {
            val signal =
                select<ParkEnd> {
                    availability.onReceive { ParkEnd.Availability }
                    ctx.refreshPackagesSignal.onReceive { ParkEnd.Refresh }
                    patienceEnded.onReceive { ParkEnd.PatienceEnded }
                }
            val ends =
                when (signal) {
                    ParkEnd.Refresh -> {
                        true
                    }

                    ParkEnd.PatienceEnded -> {
                        reason == TaskWaitReason.WaitingCooldown && ctx.isUserInitiated()
                    }

                    ParkEnd.Availability -> {
                        state.syncNetworkRound(ctx.gateway?.networkGeneration ?: 0L)
                        parkShouldReturnImmediately(state, ctx, reason)
                    }
                }
            if (ends) return signal
        }
    }

    // During a sign-in the frozen source still has free slots, so capacity says nothing about when to go on.
    private fun parkShouldReturnImmediately(
        state: RunState,
        ctx: RunContext,
        reason: TaskWaitReason,
    ): Boolean =
        when {
            ctx.isStopRequested() -> {
                true
            }

            reason == TaskWaitReason.WaitingSlot -> {
                !state.allPendingTargetsFrozen(isTargetFrozen)
            }

            else -> {
                state.hasPendingBucketWithPositiveCapacity(::effectiveCapOf) ||
                    (state.hasPendingTargets() && !state.iceBreakUsedInRound && ctx.isUserInitiated())
            }
        }

    private fun effectiveCapOf(sourceKey: String): Int {
        val cap = sourceEffectiveCap(sourceKey)
        return if (cap == Int.MAX_VALUE && gateway != null) {
            gateway.effectiveCapForSource(sourceKey, sourceKey)
        } else {
            cap
        }
    }

    private suspend fun handleLoopEvent(
        event: LoopEvent,
        state: RunState,
        ctx: RunContext,
    ): TaskOutcome<UpdateSummary>? =
        when (event) {
            is LoopEvent.PackageDone -> {
                val requeued = maybeRequeueBlockedResult(state, ctx, event.result)
                if (requeued) {
                    if (state.activeHandles.isEmpty()) {
                        state.watchdogJob?.cancel()
                        state.watchdogJob = null
                    }
                } else {
                    state.recordCompletion(event.result)
                    ctx.onStageChange(TaskStage.Running(state.resultsByPackage.size, state.scheduledPackages.size))
                    refillWindow(state, ctx)
                    if (state.activeHandles.isNotEmpty()) {
                        armWatchdog(state)
                    } else {
                        state.watchdogJob?.cancel()
                        state.watchdogJob = null
                    }
                }
                null
            }

            LoopEvent.RefreshPackages -> {
                state.beginNewRound()
                state.enqueueDelta(enabledPackages())
                ctx.onStageChange(TaskStage.Running(state.resultsByPackage.size, state.scheduledPackages.size))
                refillWindow(state, ctx)
                null
            }

            is LoopEvent.WatchdogExpired -> {
                if (event.epoch != state.watchdogEpoch) return null
                val renewalMs = watchdogRenewalMs(state)
                if (renewalMs > 0L) {
                    armWatchdog(state, renewalMs)
                    return null
                }
                UpdateTasksDiagnostics.reportFallback(
                    reporter = reporter,
                    fallbackKind = "ZeroProgressWatchdog",
                    severity = DiagnosticSeverity.WARN,
                    taskKey = CHECK_ALL_TASK_KEY,
                    operationId = ctx.operationId,
                    detailCode = FailureCode.ResourceStuck.wireName,
                    outcome = "failed",
                    stage = "running",
                    extraData =
                        mapOf(
                            "completed" to state.resultsByPackage.size.toString(),
                            "total" to state.scheduledPackages.size.toString(),
                            "timeoutMs" to zeroProgressTimeoutMs.toString(),
                        ),
                )
                TaskOutcome.Failed(TaskFailure(FailureCode.ResourceStuck, detail = "zeroProgressWatchdog"))
            }
        }

    private suspend fun drainRefreshSignals(
        state: RunState,
        ctx: RunContext,
    ) {
        var refreshed = false
        while (ctx.refreshPackagesSignal.tryReceive().isSuccess) {
            if (!refreshed) {
                refreshed = true
                state.beginNewRound()
            }
            state.enqueueDelta(enabledPackages())
            ctx.onStageChange(TaskStage.Running(state.resultsByPackage.size, state.scheduledPackages.size))
            refillWindow(state, ctx)
        }
    }

    private suspend fun refillWindow(
        state: RunState,
        ctx: RunContext,
    ) {
        if (ctx.gateway != null && state.allPendingTargetsFrozen(isTargetFrozen)) return
        val currentCap = inFlightCapProvider().coerceAtLeast(1)
        while (state.activeHandles.size < currentCap && state.hasPendingTargets()) {
            if (ctx.isStopRequested()) return
            val parkingEnabled = ctx.gateway != null
            // Only the first app of a refresh by the user may pass a pause.
            val isUserRetry = parkingEnabled && !state.iceBreakUsedInRound && ctx.isUserInitiated()
            val target =
                state.pollNextBackfillTarget(
                    effectiveCapOf = ::effectiveCapOf,
                    allowForcedFallback = !parkingEnabled,
                    allowIceBreak = isUserRetry,
                ) ?: break
            if (isUserRetry) state.iceBreakUsedInRound = true
            val handle = ctx.registerChild(target, isUserRetry)
            state.markActive(target, handle)
            state.watcherJobs[target.packageName] =
                state.childrenScope.launch {
                    val outcome = handle.await()
                    state.completedEvents.trySend(PackageCheckResult(target.packageName, outcome))
                }
        }
    }

    @Suppress("ReturnCount")
    private fun maybeRequeueBlockedResult(
        state: RunState,
        ctx: RunContext,
        result: PackageCheckResult,
    ): Boolean {
        if (ctx.gateway == null) return false
        val failure = (result.outcome as? TaskOutcome.Failed)?.error ?: return false
        if (failure.code !in RETRYABLE_FAILURE_CODES) return false
        val target = state.activeTargets[result.packageName] ?: return false
        if (effectiveCapOf(target.channelKey) > 0) return false
        if (!state.markRequeued(result.packageName)) return false
        state.requeueActiveForRetry(result.packageName, failure)
        return true
    }

    // An app held back by the request window cannot finish before it opens, so the limit starts over at that moment.
    private fun watchdogRenewalMs(state: RunState): Long {
        if (state.allUnfinishedTargetsFrozen(isTargetFrozen)) return zeroProgressTimeoutMs
        val msSinceWindowOpened = gateway?.let { gw -> gw.requestWindowOpensAtMs()?.let { gw.currentMonotonicMs() - it } }
        return if (msSinceWindowOpened == null) 0L else zeroProgressTimeoutMs - msSinceWindowOpened
    }

    private fun armWatchdog(
        state: RunState,
        timeoutMs: Long = zeroProgressTimeoutMs,
    ) {
        state.watchdogJob?.cancel()
        val epoch = ++state.watchdogEpoch
        state.watchdogJob =
            state.childrenScope.launch {
                delay(timeoutMs)
                state.watchdogExpired.trySend(epoch)
            }
    }

    @Suppress("LongParameterList")
    private class RunContext(
        val operationId: String,
        val isStopRequested: () -> Boolean,
        val refreshPackagesSignal: Channel<Unit>,
        val onStageChange: suspend (TaskStage) -> Unit,
        val closeRefreshGate: suspend () -> Boolean,
        val registerChild: suspend (target: PackageTarget, isUserRetry: Boolean) -> TaskHandle<UpdateCheckResult>,
        val gateway: NetworkGateway?,
        val isUserInitiated: () -> Boolean,
        val isSourceSuspended: (String) -> Boolean,
    )

    private enum class ParkEnd(
        val wireName: String,
    ) {
        Availability("availability"),
        Refresh("refresh"),
        PatienceEnded("patienceEnded"),
    }

    private sealed interface LoopEvent {
        data class PackageDone(
            val result: PackageCheckResult,
        ) : LoopEvent

        data object RefreshPackages : LoopEvent

        data class WatchdogExpired(
            val epoch: Long,
        ) : LoopEvent
    }

    @Suppress("TooManyFunctions", "LoopWithTooManyJumpStatements")
    private class RunState(
        parentJob: Job?,
    ) {
        val scheduledPackages = LinkedHashSet<String>()
        private val pendingBuckets = LinkedHashMap<String, ArrayDeque<PackageTarget>>()
        private val activeBySource = LinkedHashMap<String, Int>()
        private val packageSourceKey = LinkedHashMap<String, String>()
        val activeHandles = LinkedHashMap<String, TaskHandle<UpdateCheckResult>>()
        val activeTargets = LinkedHashMap<String, PackageTarget>()
        private val targetsByPackage = LinkedHashMap<String, PackageTarget>()
        val watcherJobs = LinkedHashMap<String, Job>()
        val resultsByPackage = LinkedHashMap<String, PackageCheckResult>()
        val completedEvents = Channel<PackageCheckResult>(Channel.UNLIMITED)
        val watchdogExpired = Channel<Long>(Channel.UNLIMITED)
        private val childrenSupervisor = SupervisorJob(parentJob)
        val childrenScope = CoroutineScope(childrenSupervisor)
        private val requeuedRoundByPackage = mutableMapOf<String, Long>()
        private val requeuedFailureByPackage = mutableMapOf<String, TaskFailure>()
        private var lastNetworkGeneration: Long? = null
        private var roundId = 0L
        var iceBreakUsedInRound: Boolean = false
        var watchdogJob: Job? = null
        var watchdogEpoch: Long = 0L

        fun enqueueDelta(targets: List<PackageTarget>) {
            for (target in targets) {
                targetsByPackage[target.packageName] = target
                if (scheduledPackages.add(target.packageName)) {
                    pendingBuckets.getOrPut(target.channelKey) { ArrayDeque() }.addLast(target)
                }
            }
        }

        fun hasPendingTargets(): Boolean = pendingBuckets.values.any { it.isNotEmpty() }

        fun hasCompletedPackage(): Boolean = resultsByPackage.values.any { it.outcome is TaskOutcome.Completed }

        fun hasPendingBucketWithPositiveCapacity(effectiveCapOf: (String) -> Int): Boolean =
            pendingBuckets.any { (key, bucket) -> bucket.isNotEmpty() && effectiveCapOf(key) > 0 }

        fun requeueRetryableEarlyFailures(
            effectiveCapOf: (String) -> Int,
            retryableCodes: Set<FailureCode>,
        ): Int {
            val candidates =
                resultsByPackage.entries.filter { (packageName, result) ->
                    val failure = (result.outcome as? TaskOutcome.Failed)?.error
                    val target = targetsByPackage[packageName]
                    failure != null &&
                        failure.code in retryableCodes &&
                        target != null &&
                        effectiveCapOf(target.channelKey) <= 0 &&
                        markRequeued(packageName)
                }
            for ((packageName, _) in candidates) {
                val target = targetsByPackage[packageName] ?: continue
                resultsByPackage.remove(packageName)
                requeuedFailureByPackage.remove(packageName)
                pendingBuckets.getOrPut(target.channelKey) { ArrayDeque() }.addFirst(target)
            }
            return candidates.size
        }

        fun syncNetworkRound(generation: Long) {
            val previous = lastNetworkGeneration
            if (previous == null) {
                lastNetworkGeneration = generation
                return
            }
            if (previous != generation) {
                lastNetworkGeneration = generation
                beginNewRound()
            }
        }

        fun beginNewRound() {
            roundId += 1L
            iceBreakUsedInRound = false
            requeuedRoundByPackage.clear()
        }

        fun markRequeued(packageName: String): Boolean {
            if (requeuedRoundByPackage[packageName] == roundId) return false
            requeuedRoundByPackage[packageName] = roundId
            return true
        }

        fun requeuedFailure(packageName: String): TaskFailure? =
            requeuedFailureByPackage[packageName]?.also {
                requeuedFailureByPackage.remove(packageName)
            }

        fun allPendingBucketsBlocked(effectiveCapOf: (String) -> Int): Boolean =
            pendingBuckets.isNotEmpty() && pendingBuckets.keys.all { effectiveCapOf(it) <= 0 }

        fun pollNextBackfillTarget(
            effectiveCapOf: (String) -> Int,
            allowForcedFallback: Boolean,
            allowIceBreak: Boolean,
        ): PackageTarget? {
            pendingBuckets.entries.removeAll { it.value.isEmpty() }
            val chosenKey =
                pendingBuckets.keys
                    .asSequence()
                    .filter { key ->
                        val active = activeBySource[key] ?: 0
                        val cap = effectiveCapOf(key)
                        cap > 0 && active < cap
                    }.minByOrNull { key -> activeBySource[key] ?: 0 }
                    ?: when {
                        activeHandles.isNotEmpty() -> null
                        allowIceBreak || allowForcedFallback -> pendingBuckets.keys.firstOrNull()
                        else -> null
                    }
            val bucket = chosenKey?.let { pendingBuckets[it] }
            val target = bucket?.removeFirstOrNull()
            if (chosenKey != null && bucket != null && bucket.isEmpty()) {
                pendingBuckets.remove(chosenKey)
            }
            return target
        }

        fun markActive(
            target: PackageTarget,
            handle: TaskHandle<UpdateCheckResult>,
        ) {
            val key = target.channelKey
            activeTargets[target.packageName] = target
            packageSourceKey[target.packageName] = key
            activeBySource[key] = (activeBySource[key] ?: 0) + 1
            activeHandles[target.packageName] = handle
        }

        fun recordCompletion(result: PackageCheckResult) {
            requeuedFailureByPackage.remove(result.packageName)
            activeHandles.remove(result.packageName)
            activeTargets.remove(result.packageName)
            watcherJobs.remove(result.packageName)
            packageSourceKey.remove(result.packageName)?.let { key ->
                val next = (activeBySource[key] ?: 0) - 1
                if (next <= 0) activeBySource.remove(key) else activeBySource[key] = next
            }
            resultsByPackage[result.packageName] = result
        }

        fun requeueActiveForRetry(
            packageName: String,
            failure: TaskFailure,
        ) {
            val target = activeTargets.remove(packageName) ?: return
            requeuedFailureByPackage[packageName] = failure
            activeHandles.remove(packageName)
            watcherJobs.remove(packageName)
            packageSourceKey.remove(packageName)?.let { key ->
                val next = (activeBySource[key] ?: 0) - 1
                if (next <= 0) activeBySource.remove(key) else activeBySource[key] = next
            }
            pendingBuckets.getOrPut(target.channelKey) { ArrayDeque() }.addFirst(target)
        }

        fun drainSuspendedBlockedBuckets(
            effectiveCapOf: (String) -> Int,
            isSourceSuspended: (String) -> Boolean,
            failureFor: (String, String) -> TaskFailure,
        ): Map<String, Int> {
            val drained = mutableMapOf<String, Int>()
            val keys = pendingBuckets.keys.toList()
            for (key in keys) {
                if (!isSourceSuspended(key) || effectiveCapOf(key) > 0) continue
                val bucket = pendingBuckets.remove(key) ?: continue
                if (bucket.isNotEmpty()) drained[key] = bucket.size
                for (target in bucket) {
                    resultsByPackage[target.packageName] =
                        PackageCheckResult(
                            packageName = target.packageName,
                            outcome = TaskOutcome.Failed(failureFor(key, target.packageName)),
                        )
                }
            }
            return drained
        }

        fun pendingTargetCount(): Int = pendingBuckets.values.sumOf { it.size }

        fun blockedPendingSourceKeys(effectiveCapOf: (String) -> Int): List<String> =
            pendingBuckets
                .filter { (key, bucket) -> bucket.isNotEmpty() && effectiveCapOf(key) <= 0 }
                .keys
                .sorted()

        fun closeAndDetach() {
            watchdogJob?.cancel()
            for (handle in activeHandles.values) handle.detachWait()
            for (job in watcherJobs.values) job.cancel()
            childrenSupervisor.cancel()
            completedEvents.close()
            watchdogExpired.close()
        }

        fun allUnfinishedTargetsFrozen(isFrozen: (PackageTarget) -> Boolean): Boolean {
            val unfinished =
                pendingTargets() + activeTargets.values.toList()
            return unfinished.isNotEmpty() && unfinished.all(isFrozen)
        }

        fun allPendingTargetsFrozen(isFrozen: (PackageTarget) -> Boolean): Boolean {
            val unfinished = pendingTargets()
            return unfinished.isNotEmpty() && unfinished.all(isFrozen)
        }

        private fun pendingTargets(): List<PackageTarget> = pendingBuckets.values.flatMap { it }
    }

    private companion object {
        const val CHECK_ALL_TASK_KEY = "update-check-all"

        // Longer than the 2 s the gateway takes to find out whether the connection is back.
        const val USER_PARK_LIMIT_MS = 3_000L
        val RETRYABLE_FAILURE_CODES = setOf(FailureCode.NetworkUnreachable, FailureCode.CooldownActive)
    }
}
