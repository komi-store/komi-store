package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.PackageCheckResult
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskHandle
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.TaskStage
import zed.rainxch.core.domain.scheduling.UpdateSummary

// Runs a single checkAll round using per-source lazy-pull backpressure: targets stay in light
// source buckets (0 coroutines, 0 queue slots) and saturated sources pause pulling while idle
// channels and js:* dynamic sources immediately backfill available global slots.
internal class CheckAllRunner(
    private val inFlightCapProvider: () -> Int,
    private val zeroProgressTimeoutMs: Long,
    private val enabledPackages: suspend () -> List<PackageTarget>,
    private val reporter: DiagnosticReporter,
    private val sourceEffectiveCap: (String) -> Int = { Int.MAX_VALUE },
    private val isTargetFrozen: (PackageTarget) -> Boolean = { false },
    private val beforeRefreshGateCheck: suspend () -> Unit = {},
    private val afterRefreshGateClosed: suspend () -> Unit = {},
) {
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
        registerChild: suspend (PackageTarget) -> TaskHandle<UpdateCheckResult>,
        closeRefreshGate: suspend () -> Boolean = { false },
    ): TaskOutcome<UpdateSummary> {
        val ctx =
            RunContext(
                operationId = operationId,
                isStopRequested = isStopRequested,
                refreshPackagesSignal = refreshPackagesSignal,
                onStageChange = onStageChange,
                closeRefreshGate = closeRefreshGate,
                registerChild = registerChild,
            )
        val state = RunState(currentCoroutineContext()[Job])
        try {
            state.enqueueDelta(enabledPackages())
            if (state.scheduledPackages.isEmpty()) return TaskOutcome.Completed(UpdateSummary(emptyList()))
            ctx.onStageChange(TaskStage.Running(0, state.scheduledPackages.size))
            refillWindow(state, ctx)
            armWatchdog(state)

            while (true) {
                driveSelectLoop(state, ctx)?.let { return it }
                beforeRefreshGateCheck()
                if (!ctx.closeRefreshGate()) {
                    afterRefreshGateClosed()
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

    @Suppress("ReturnCount")
    private suspend fun driveSelectLoop(
        state: RunState,
        ctx: RunContext,
    ): TaskOutcome<UpdateSummary>? {
        while (true) {
            if (ctx.isStopRequested()) return TaskOutcome.Cancelled
            drainRefreshSignals(state, ctx)
            if (state.activeHandles.isEmpty()) {
                if (!state.hasPendingTargets()) return null
                refillWindow(state, ctx)
                if (state.activeHandles.isEmpty()) return null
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

    private suspend fun handleLoopEvent(
        event: LoopEvent,
        state: RunState,
        ctx: RunContext,
    ): TaskOutcome<UpdateSummary>? =
        when (event) {
            is LoopEvent.PackageDone -> {
                state.recordCompletion(event.result)
                ctx.onStageChange(TaskStage.Running(state.resultsByPackage.size, state.scheduledPackages.size))
                refillWindow(state, ctx)
                if (state.activeHandles.isNotEmpty()) {
                    armWatchdog(state)
                } else {
                    state.watchdogJob?.cancel()
                    state.watchdogJob = null
                }
                null
            }

            LoopEvent.RefreshPackages -> {
                state.enqueueDelta(enabledPackages())
                ctx.onStageChange(TaskStage.Running(state.resultsByPackage.size, state.scheduledPackages.size))
                refillWindow(state, ctx)
                null
            }

            is LoopEvent.WatchdogExpired -> {
                if (event.epoch != state.watchdogEpoch) return null
                if (state.allUnfinishedTargetsFrozen(isTargetFrozen)) {
                    armWatchdog(state)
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
        while (ctx.refreshPackagesSignal.tryReceive().isSuccess) {
            state.enqueueDelta(enabledPackages())
            ctx.onStageChange(TaskStage.Running(state.resultsByPackage.size, state.scheduledPackages.size))
            refillWindow(state, ctx)
        }
    }

    private suspend fun refillWindow(
        state: RunState,
        ctx: RunContext,
    ) {
        val currentCap = inFlightCapProvider().coerceAtLeast(1)
        while (state.activeHandles.size < currentCap && state.hasPendingTargets()) {
            if (ctx.isStopRequested()) return
            val target = state.pollNextBackfillTarget(sourceEffectiveCap) ?: break
            val handle = ctx.registerChild(target)
            state.markActive(target, handle)
            state.watcherJobs[target.packageName] =
                state.childrenScope.launch {
                    val outcome = handle.await()
                    state.completedEvents.trySend(PackageCheckResult(target.packageName, outcome))
                }
        }
    }

    private fun armWatchdog(state: RunState) {
        state.watchdogJob?.cancel()
        val epoch = ++state.watchdogEpoch
        state.watchdogJob =
            state.childrenScope.launch {
                delay(zeroProgressTimeoutMs)
                state.watchdogExpired.trySend(epoch)
            }
    }

    private class RunContext(
        val operationId: String,
        val isStopRequested: () -> Boolean,
        val refreshPackagesSignal: Channel<Unit>,
        val onStageChange: suspend (TaskStage) -> Unit,
        val closeRefreshGate: suspend () -> Boolean,
        val registerChild: suspend (PackageTarget) -> TaskHandle<UpdateCheckResult>,
    )

    private sealed interface LoopEvent {
        data class PackageDone(
            val result: PackageCheckResult,
        ) : LoopEvent

        data object RefreshPackages : LoopEvent

        data class WatchdogExpired(
            val epoch: Long,
        ) : LoopEvent
    }

    private class RunState(
        parentJob: Job?,
    ) {
        val scheduledPackages = LinkedHashSet<String>()
        private val pendingBuckets = LinkedHashMap<String, ArrayDeque<PackageTarget>>()
        private val activeBySource = LinkedHashMap<String, Int>()
        private val packageSourceKey = LinkedHashMap<String, String>()
        val activeHandles = LinkedHashMap<String, TaskHandle<UpdateCheckResult>>()
        val activeTargets = LinkedHashMap<String, PackageTarget>()
        val watcherJobs = LinkedHashMap<String, Job>()
        val resultsByPackage = LinkedHashMap<String, PackageCheckResult>()
        val completedEvents = Channel<PackageCheckResult>(Channel.UNLIMITED)
        val watchdogExpired = Channel<Long>(Channel.UNLIMITED)
        private val childrenSupervisor = SupervisorJob(parentJob)
        val childrenScope = CoroutineScope(childrenSupervisor)
        var watchdogJob: Job? = null
        var watchdogEpoch: Long = 0L

        fun enqueueDelta(targets: List<PackageTarget>) {
            for (target in targets) {
                if (scheduledPackages.add(target.packageName)) {
                    pendingBuckets.getOrPut(target.channelKey) { ArrayDeque() }.addLast(target)
                }
            }
        }

        fun hasPendingTargets(): Boolean = pendingBuckets.values.any { it.isNotEmpty() }

        fun pollNextBackfillTarget(effectiveCapOf: (String) -> Int): PackageTarget? {
            pendingBuckets.entries.removeAll { it.value.isEmpty() }
            val chosenKey =
                pendingBuckets.keys
                    .asSequence()
                    .filter { key ->
                        val active = activeBySource[key] ?: 0
                        val cap = effectiveCapOf(key)
                        cap > 0 && active < cap
                    }.minByOrNull { key -> activeBySource[key] ?: 0 }
                    ?: if (activeHandles.isEmpty()) pendingBuckets.keys.firstOrNull() else null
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
            activeHandles.remove(result.packageName)
            activeTargets.remove(result.packageName)
            watcherJobs.remove(result.packageName)
            packageSourceKey.remove(result.packageName)?.let { key ->
                val next = (activeBySource[key] ?: 0) - 1
                if (next <= 0) activeBySource.remove(key) else activeBySource[key] = next
            }
            resultsByPackage[result.packageName] = result
        }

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

        private fun pendingTargets(): List<PackageTarget> = pendingBuckets.values.flatMap { it }
    }

    private companion object {
        const val CHECK_ALL_TASK_KEY = "update-check-all"
    }
}
