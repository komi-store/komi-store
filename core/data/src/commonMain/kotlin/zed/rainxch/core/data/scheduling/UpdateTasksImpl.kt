package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.network.BackgroundRequest
import zed.rainxch.core.data.scheduling.UpdateOperationModels.AllTaskHandle
import zed.rainxch.core.data.scheduling.UpdateOperationModels.CheckAllOperation
import zed.rainxch.core.data.scheduling.UpdateOperationModels.WindowHandle
import zed.rainxch.core.data.scheduling.UpdateOperationModels.WindowOperation
import zed.rainxch.core.data.scheduling.UpdateOperationModels.WindowSlot
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskHandle
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.TaskStage
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import zed.rainxch.core.domain.scheduling.UpdateSummary
import zed.rainxch.core.domain.scheduling.UpdateTasks
import kotlin.random.Random

// Single-entry pump coordinator for named update-check operations. Owns per-package Join,
// demand escalation, unidirectional hop progression, zombie L1/L2 recheck, and checkAll rules.
@Suppress("TooManyFunctions", "LongParameterList", "TooGenericExceptionCaught", "LargeClass")
internal class UpdateTasksImpl(
    private val scope: CoroutineScope,
    private val checker: UpdateWindowChecker,
    private val enabledPackages: suspend () -> List<PackageTarget>,
    private val logger: KomiStoreLogger,
    private val monotonicClock: MonotonicClock,
    private val gateway: NetworkGateway? = null,
    private val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
    private val inFlightCap: Int = DEFAULT_IN_FLIGHT_CAP,
    private val maxDeferRetries: Int = DEFAULT_MAX_DEFER_RETRIES,
    private val maxWaitSignalRetries: Int = DEFAULT_MAX_WAIT_SIGNAL_RETRIES,
    private val stopConfirmTimeoutMs: Long = DEFAULT_STOP_CONFIRM_TIMEOUT_MS,
    private val zombieL1WaitMs: Long = DEFAULT_ZOMBIE_L1_WAIT_MS,
    private val zombieL2WaitMs: Long = DEFAULT_ZOMBIE_L2_WAIT_MS,
    private val slowHeartbeatIntervalMs: Long = DEFAULT_SLOW_HEARTBEAT_INTERVAL_MS,
    private val zeroProgressTimeoutMs: Long = DEFAULT_ZERO_PROGRESS_TIMEOUT_MS,
    private val manualCheckAllCooldownMs: Long = DEFAULT_MANUAL_CHECK_ALL_COOLDOWN_MS,
    private val autoCheckAllFailureBackoffMs: Long = DEFAULT_AUTO_CHECK_ALL_FAILURE_BACKOFF_MS,
    private val deferJitterMs: () -> Long = { Random.nextLong(0L, MAX_DEFER_JITTER_EXCLUSIVE_MS) },
) : UpdateTasks {
    private val registryMutex = Mutex()
    private val effectiveInFlightCapProvider: () -> Int = {
        UpdateTasksHelper.resolveDynamicInFlightCap(inFlightCap, gateway)
    }
    private val gate =
        WindowExecutionGate<WindowOperation>(
            capacityProvider = effectiveInFlightCapProvider,
            maxQueueCapacityProvider = { gateway?.config?.maxQueueCapacity ?: NetworkGatewayConfig.DEFAULT_MAX_QUEUE_CAPACITY },
            spareShedWatermarkProvider = { gateway?.config?.spareShedWatermark ?: NetworkGatewayConfig.DEFAULT_SPARE_SHED_WATERMARK },
            reporter = reporter,
        )
    private val checkAllRunner =
        CheckAllRunner(
            inFlightCapProvider = effectiveInFlightCapProvider,
            zeroProgressTimeoutMs = zeroProgressTimeoutMs,
            enabledPackages = enabledPackages,
            reporter = reporter,
            sourceEffectiveCap = { key -> UpdateTasksHelper.resolveSourceEffectiveCap(key, gateway) },
        )
    private val stopSupervisor =
        UpdateTaskStopSupervisor(
            scope = scope,
            registryMutex = registryMutex,
            gateway = gateway,
            reporter = reporter,
            logger = logger,
            stopConfirmTimeoutMs = stopConfirmTimeoutMs,
            zombieL1WaitMs = zombieL1WaitMs,
            zombieL2WaitMs = zombieL2WaitMs,
        )
    private val windows = mutableMapOf<String, WindowSlot>()
    private var checkAllOperation: CheckAllOperation? = null
    private var nextOperationNumber = 1L
    private var signalEpoch = 0L
    private var slowHeartbeatJob: Job? = null
    private var manualCooldownUntilMs: Long? = null

    internal val peakQueuedCountForTest: Int
        get() = gate.peakQueuedCount
    private var autoFailureBackoffUntilMs: Long? = null

    internal val peakQueuedCount: Int get() = gate.peakQueuedCount

    init {
        if (gateway != null) {
            scope.launch {
                gateway.availabilitySignals.collect {
                    registryMutex.withLock {
                        signalEpoch += 1L
                        pumpLocked()
                    }
                }
            }
        }
    }

    override suspend fun checkWindow(
        packageName: String,
        demand: TaskDemand,
        userInitiated: Boolean,
    ): TaskHandle<UpdateCheckResult> =
        registryMutex.withLock {
            registerWindowLocked(packageName, demand, userInitiated, parent = null)
        }

    override suspend fun checkAll(
        demand: TaskDemand,
        userInitiated: Boolean,
    ): TaskHandle<UpdateSummary> =
        registryMutex.withLock {
            val running = checkAllOperation
            if (running != null && !running.outcome.isCompleted && !running.stopRequested) {
                val ticket = running.addWaiter(demand, userInitiated)
                running.refreshPackagesSignal.trySend(Unit)
                AllTaskHandle(running, ticket, ::stopCheckAllIfNobodyWaits)
            } else {
                startOrRejectCheckAllLocked(demand, userInitiated)
            }
        }

    override suspend fun cancelWindow(packageName: String) {
        registryMutex.withLock {
            val slot = windows[packageName] ?: return@withLock
            slot.pending?.let { requestWindowStopLocked(it) }
            slot.current?.let { requestWindowStopLocked(it) }
        }
    }

    override suspend fun cancelAll() {
        registryMutex.withLock {
            checkAllOperation?.let { requestCheckAllStopLocked(it) }
        }
    }

    override suspend fun resetSoftState() {
        gateway?.resetSoftState()
        registryMutex.withLock {
            manualCooldownUntilMs = null
            autoFailureBackoffUntilMs = null
            signalEpoch += 1L
            gate.clearBlockedEpoch()
            pumpLocked()
        }
    }

    internal suspend fun notifySignal() {
        registryMutex.withLock {
            signalEpoch += 1L
            pumpLocked()
        }
    }

    private fun startOrRejectCheckAllLocked(
        demand: TaskDemand,
        userInitiated: Boolean,
    ): TaskHandle<UpdateSummary> {
        val nowMs = monotonicClock.nowMs()
        val blockedUntil =
            if (userInitiated) {
                manualCooldownUntilMs?.takeIf { nowMs < it }
            } else {
                autoFailureBackoffUntilMs?.takeIf { nowMs < it }
            }
        return if (blockedUntil != null) {
            val detail = if (userInitiated) "manualCooldown" else "autoFailureBackoff"
            immediateFailedHandle(TaskFailure(FailureCode.CooldownActive, blockedUntil - nowMs, detail))
        } else {
            val operation = CheckAllOperation(nextOperationId())
            val ticket = operation.addWaiter(demand, userInitiated)
            checkAllOperation = operation
            operation.job = scope.launch { executeCheckAllOperation(operation) }
            AllTaskHandle(operation, ticket, ::stopCheckAllIfNobodyWaits)
        }
    }

    private fun registerWindowLocked(
        packageName: String,
        demand: TaskDemand,
        userInitiated: Boolean,
        parent: CheckAllOperation?,
        sourceKey: String? = null,
    ): WindowHandle {
        val slot = windows.getOrPut(packageName) { WindowSlot() }
        val current = slot.current
        return when {
            current == null || current.outcome.isCompleted -> {
                val op = WindowOperation(packageName, nextOperationId(), parent, initialSourceKey = sourceKey)
                val ticket = op.addWaiter(demand, userInitiated)
                slot.current = op
                enqueueOperationLocked(op)
                WindowHandle(op, ticket, ::stopWindowIfNobodyWaits)
            }

            current.stopRequested -> {
                val existingPending = slot.pending?.takeIf { !it.outcome.isCompleted && !it.stopRequested }
                val replacement =
                    existingPending
                        ?: WindowOperation(packageName, nextOperationId(), parent, initialSourceKey = sourceKey).also { created ->
                            slot.pending = created
                            created.zombieWaitJob = scope.launch { awaitZombieAndPromote(current, created) }
                        }
                WindowHandle(replacement, replacement.addWaiter(demand, userInitiated), ::stopWindowIfNobodyWaits)
            }

            else -> {
                if (current.sourceKey == null && sourceKey != null) current.sourceKey = sourceKey
                val ticket = current.addWaiter(demand, userInitiated)
                pumpLocked()
                WindowHandle(current, ticket, ::stopWindowIfNobodyWaits)
            }
        }
    }

    private fun enqueueOperationLocked(
        op: WindowOperation,
        readyAtMonotonicMs: Long? = null,
        blockedSignalEpoch: Long? = null,
    ) {
        if (op.stopRequested || op.outcome.isCompleted) return
        val enqueueResult =
            gate.enqueue(
                item = op,
                demandProvider = { op.effectiveDemand() },
                sourceKeyProvider = { op.currentHost ?: op.sourceKey },
                readyAtMonotonicMs = readyAtMonotonicMs,
                blockedSignalEpoch = blockedSignalEpoch,
            )
        when (enqueueResult) {
            WindowExecutionGate.EnqueueResult.ShedSpareAtWatermark -> {
                finishWindowOperationLocked(
                    op,
                    TaskOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable, detail = "queueWatermarkShed")),
                )
            }

            WindowExecutionGate.EnqueueResult.RejectedQueueFull -> {
                finishWindowOperationLocked(
                    op,
                    TaskOutcome.Failed(TaskFailure(FailureCode.ResourceStuck, detail = "queueCapacitySaturated")),
                )
            }

            WindowExecutionGate.EnqueueResult.Enqueued,
            WindowExecutionGate.EnqueueResult.AlreadyPresent,
            -> {
                ensureSlowHeartbeatLocked()
                pumpLocked()
            }
        }
    }

    private fun pumpLocked() {
        val nowMs = monotonicClock.nowMs()
        val activeForSource: (String) -> Int = { key -> UpdateTasksHelper.resolveSourceActiveCount(key, gateway) }
        val capForSource: (String) -> Int = { key -> UpdateTasksHelper.resolveSourceEffectiveCap(key, gateway) }
        var next = gate.pollNextReady(nowMs, signalEpoch, activeForSource, capForSource)
        while (next != null) {
            if (next.stopRequested || next.outcome.isCompleted) {
                gate.releaseActive()
            } else {
                val epochAtDispatch = signalEpoch
                val target = next
                target.stage.value = TaskStage.Running(completedCount = 0, totalCount = 1)
                target.runningAttemptJob = scope.launch { executeWindowAttempt(target, epochAtDispatch) }
            }
            next = gate.pollNextReady(nowMs, signalEpoch, activeForSource, capForSource)
        }
        if (gate.pendingSize == 0) {
            slowHeartbeatJob?.cancel()
            slowHeartbeatJob = null
        }
    }

    private fun ensureSlowHeartbeatLocked() {
        if (gate.pendingSize == 0 || slowHeartbeatJob?.isActive == true) return
        slowHeartbeatJob =
            scope.launch {
                while (isActive) {
                    delay(slowHeartbeatIntervalMs)
                    if (!runSlowHeartbeatTick()) return@launch
                }
            }
    }

    private suspend fun runSlowHeartbeatTick(): Boolean =
        registryMutex.withLock {
            if (gate.pendingSize == 0) {
                slowHeartbeatJob = null
                return@withLock false
            }
            val stalled = gate.firstStalledCandidate(monotonicClock.nowMs())
            if (stalled != null) {
                UpdateTasksDiagnostics.reportFallback(
                    reporter = reporter,
                    fallbackKind = "MissedWakeupRecovered",
                    severity = DiagnosticSeverity.WARN,
                    taskKey = stalled.taskKey,
                    operationId = stalled.operationId,
                    parentOperationId = stalled.parentOperationId,
                    stage = "queued",
                    extraData = mapOf("pendingCount" to gate.pendingSize.toString()),
                )
                signalEpoch += 1L
                gate.clearBlockedEpoch()
                pumpLocked()
            }
            true
        }

    private suspend fun executeWindowAttempt(
        op: WindowOperation,
        epochAtDispatch: Long,
    ) {
        val demandAtRun = op.effectiveDemand()
        val userInitiatedAtRun = op.isUserInitiated()
        op.demandAtRun = demandAtRun
        op.userInitiatedAtRun = userInitiatedAtRun
        val request =
            WindowCheckRequest(
                packageName = op.packageName,
                operationId = op.operationId,
                parentOperationId = op.parentOperationId,
                hopIndex = op.hopIndex,
                demand = demandAtRun,
                userInitiated = userInitiatedAtRun,
                onHostSelected = { host -> op.currentHost = host },
            )
        val runResult = invokeChecker(op, request, demandAtRun)
        settleWindowAttempt(op, runResult, epochAtDispatch)
    }

    private suspend fun invokeChecker(
        op: WindowOperation,
        request: WindowCheckRequest,
        demandAtRun: TaskDemand,
    ): AttemptExecution =
        try {
            if (op.stopRequested) {
                AttemptExecution()
            } else {
                val outcome =
                    if (demandAtRun != TaskDemand.ForegroundNeeded) {
                        withContext(BackgroundRequest()) { checker.check(request) }
                    } else {
                        checker.check(request)
                    }
                AttemptExecution(outcome = outcome)
            }
        } catch (e: CancellationException) {
            if (!op.stopRequested) throw e
            AttemptExecution()
        } catch (e: Exception) {
            logger.error("Update check failed for ${op.packageName}", e)
            AttemptExecution(unexpectedError = e, crashed = true)
        }

    private suspend fun settleWindowAttempt(
        op: WindowOperation,
        runResult: AttemptExecution,
        epochAtDispatch: Long,
    ) {
        var zombieExitHost: String? = null
        var zombieEnterSignal: CompletableDeferred<Unit>? = null
        withContext(NonCancellable) {
            registryMutex.withLock {
                op.runningAttemptJob = null
                gate.releaseActive()
                zombieExitHost =
                    handleAttemptFinishedLocked(op, runResult.outcome, runResult.unexpectedError, epochAtDispatch)
                zombieEnterSignal = op.zombieEnterReported
            }
            zombieExitHost?.let { host ->
                zombieEnterSignal?.await()
                gateway?.reportSignal(
                    egress = zombieEgress(host),
                    signal = AdapterSignal.ZombieChanged(delta = -1, crashed = runResult.crashed),
                    context = NetworkAttemptContext(op.operationId, NETWORK_CONTEXT_OWNER, parentOperationId = op.parentOperationId),
                )
            }
        }
    }

    @Suppress("ReturnCount")
    private fun handleAttemptFinishedLocked(
        op: WindowOperation,
        outcome: WindowCheckOutcome?,
        unexpectedError: Throwable?,
        epochAtDispatch: Long,
    ): String? {
        if (op.stopRequested) return finishWindowOperationLocked(op, TaskOutcome.Cancelled)
        if (unexpectedError != null) {
            return finishWindowOperationLocked(
                op,
                TaskOutcome.Failed(TaskFailure(FailureCode.Unexpected, detail = unexpectedError::class.simpleName)),
            )
        }
        return when (outcome) {
            null -> finishWindowOperationLocked(op, TaskOutcome.Cancelled)

            is WindowCheckOutcome.Completed -> finishWindowOperationLocked(op, TaskOutcome.Completed(outcome.result))

            WindowCheckOutcome.PackageNotTracked,
            WindowCheckOutcome.CheckDisabled,
            -> finishWindowOperationLocked(op, upToDateOutcome())

            is WindowCheckOutcome.Failed -> finishWindowOperationLocked(op, TaskOutcome.Failed(outcome.failure))

            is WindowCheckOutcome.AdvanceHop -> handleAdvanceHopLocked(op, outcome)

            is WindowCheckOutcome.DeferUntil -> handleDeferUntilLocked(op, outcome)

            is WindowCheckOutcome.WaitSignal -> handleWaitSignalLocked(op, outcome, epochAtDispatch)
        }
    }

    private fun handleAdvanceHopLocked(
        op: WindowOperation,
        outcome: WindowCheckOutcome.AdvanceHop,
    ): String? {
        require(outcome.nextHopIndex > op.hopIndex) {
            "hopIndex must strictly advance: ${op.hopIndex} -> ${outcome.nextHopIndex}"
        }
        op.hopIndex = outcome.nextHopIndex
        outcome.host?.let { op.currentHost = it }
        op.stage.value = TaskStage.Queued(TaskWaitReason.RetryingHop)
        enqueueOperationLocked(op)
        return null
    }

    private fun handleDeferUntilLocked(
        op: WindowOperation,
        outcome: WindowCheckOutcome.DeferUntil,
    ): String? {
        op.deferRetries += 1
        return if (op.deferRetries > maxDeferRetries) {
            finishWindowOperationLocked(op, TaskOutcome.Failed(TaskFailure(FailureCode.CooldownActive, detail = outcome.reason)))
        } else {
            val wakeAtMs = outcome.monotonicAtMs + deferJitterMs().coerceAtLeast(0L)
            op.stage.value = TaskStage.Queued(TaskWaitReason.WaitingCooldown)
            scheduleDeferredWakeLocked(op, wakeAtMs)
            enqueueOperationLocked(op, readyAtMonotonicMs = wakeAtMs)
            null
        }
    }

    private fun handleWaitSignalLocked(
        op: WindowOperation,
        outcome: WindowCheckOutcome.WaitSignal,
        epochAtDispatch: Long,
    ): String? {
        op.waitSignalRetries += 1
        return if (op.waitSignalRetries > maxWaitSignalRetries) {
            finishWindowOperationLocked(op, TaskOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable, detail = outcome.reason)))
        } else {
            op.stage.value = TaskStage.Queued(TaskWaitReason.WaitingSlot)
            enqueueOperationLocked(op, blockedSignalEpoch = epochAtDispatch)
            null
        }
    }

    private fun scheduleDeferredWakeLocked(
        op: WindowOperation,
        wakeAtMs: Long,
    ) {
        op.deferTimerJob?.cancel()
        val delayMs = (wakeAtMs - monotonicClock.nowMs()).coerceAtLeast(1L)
        op.deferTimerJob =
            scope.launch {
                delay(delayMs)
                registryMutex.withLock {
                    if (!op.stopRequested && !op.outcome.isCompleted) {
                        gate.markTimeReady(op)
                        pumpLocked()
                    }
                }
            }
    }

    private fun finishWindowOperationLocked(
        op: WindowOperation,
        result: TaskOutcome<UpdateCheckResult>,
    ): String? {
        if (op.outcome.isCompleted) return null
        op.cancelAuxiliaryJobs()
        gate.remove(op)
        op.stage.value = TaskStage.Terminal
        UpdateTasksDiagnostics.reportWindowOutcome(reporter, op, result)
        val zombieHost = if (op.markedZombie) op.zombieHostReported ?: op.currentHost else null
        val slot = windows[op.packageName]
        if (slot != null) {
            when {
                slot.current === op && slot.pending == null -> {
                    windows.remove(op.packageName)
                }

                slot.current === op && slot.pending != null -> {
                    val nextOp = slot.pending!!
                    slot.pending = null
                    nextOp.zombieWaitJob?.cancel()
                    nextOp.zombieWaitJob = null
                    if (!nextOp.stopRequested && !nextOp.outcome.isCompleted) {
                        slot.current = nextOp
                        enqueueOperationLocked(nextOp)
                    } else {
                        windows.remove(op.packageName)
                    }
                }

                slot.pending === op -> {
                    slot.pending = null
                }
            }
        }
        op.outcome.complete(result)
        pumpLocked()
        return zombieHost
    }

    private fun requestWindowStopLocked(op: WindowOperation) {
        if (op.outcome.isCompleted || op.stopRequested) return
        op.stopRequested = true
        op.deferTimerJob?.cancel()
        op.deferTimerJob = null
        UpdateTasksDiagnostics.reportStop(reporter, op.taskKey, op.operationId, op.parentOperationId, "stopRequested")

        val running = op.runningAttemptJob
        when {
            op.zombieWaitJob != null && running == null -> {
                op.zombieWaitJob?.cancel()
                finishWindowOperationLocked(op, TaskOutcome.Cancelled)
            }

            running == null -> {
                gate.remove(op)
                finishWindowOperationLocked(op, TaskOutcome.Cancelled)
            }

            else -> {
                op.stage.value = TaskStage.Stopping
                running.cancel()
                op.stopSupervisorJob = stopSupervisor.launchWindowStopSupervisor(op)
            }
        }
    }

    private suspend fun awaitZombieAndPromote(
        oldOp: WindowOperation,
        replacement: WindowOperation,
    ) {
        stopSupervisor.awaitZombieAndPromote(
            oldOp = oldOp,
            replacement = replacement,
            windows = windows,
            enqueueLocked = { op -> enqueueOperationLocked(op) },
            finishLocked = { op, outcome -> finishWindowOperationLocked(op, outcome) },
        )
    }

    private suspend fun executeCheckAllOperation(operation: CheckAllOperation) {
        var result: TaskOutcome<UpdateSummary> = TaskOutcome.Failed(TaskFailure(FailureCode.Unexpected, detail = "notStarted"))
        try {
            result =
                if (operation.stopRequested) {
                    TaskOutcome.Cancelled
                } else {
                    checkAllRunner.run(
                        operationId = operation.operationId,
                        isStopRequested = { operation.stopRequested },
                        refreshPackagesSignal = operation.refreshPackagesSignal,
                        onStageChange = { operation.stage.value = it },
                        registerChild = { target ->
                            registryMutex.withLock {
                                registerWindowLocked(
                                    packageName = target.packageName,
                                    demand = operation.effectiveDemand(),
                                    userInitiated = operation.isUserInitiated(),
                                    parent = operation,
                                    sourceKey = target.channelKey,
                                )
                            }
                        },
                    )
                }
            if (!currentCoroutineContext().isActive && operation.stopRequested) result = TaskOutcome.Cancelled
        } catch (e: CancellationException) {
            result =
                if (operation.stopRequested) {
                    TaskOutcome.Cancelled
                } else {
                    TaskOutcome.Failed(TaskFailure(FailureCode.Unexpected, detail = "cancelled"))
                }
            if (!operation.stopRequested) throw e
        } catch (e: Exception) {
            logger.error("Check all failed", e)
            result = TaskOutcome.Failed(TaskFailure(FailureCode.Unexpected, detail = e::class.simpleName))
        } finally {
            withContext(NonCancellable) {
                registryMutex.withLock {
                    operation.stopSupervisorJob?.cancel()
                    operation.stopSupervisorJob = null
                    operation.stage.value = TaskStage.Terminal
                    recordCheckAllTerminalCooldownLocked(result)
                    UpdateTasksDiagnostics.reportCheckAllOutcome(reporter, CHECK_ALL_TASK_KEY, operation, result)
                    if (checkAllOperation === operation) checkAllOperation = null
                    operation.outcome.complete(result)
                }
            }
        }
    }

    private fun recordCheckAllTerminalCooldownLocked(result: TaskOutcome<UpdateSummary>) {
        val updated =
            UpdateTasksHelper.computeCheckAllCooldown(
                result = result,
                terminalNow = monotonicClock.nowMs(),
                policy = UpdateTasksHelper.CooldownPolicy(manualCheckAllCooldownMs, autoCheckAllFailureBackoffMs),
                previous = UpdateTasksHelper.CooldownUpdate(manualCooldownUntilMs, autoFailureBackoffUntilMs),
            )
        manualCooldownUntilMs = updated.manualCooldownUntilMs
        autoFailureBackoffUntilMs = updated.autoFailureBackoffUntilMs
    }

    private fun requestCheckAllStopLocked(operation: CheckAllOperation) {
        if (operation.outcome.isCompleted || operation.stopRequested) return
        operation.stopRequested = true
        operation.stage.value = TaskStage.Stopping
        UpdateTasksDiagnostics.reportStop(reporter, CHECK_ALL_TASK_KEY, operation.operationId, null, "stopRequested")
        val job = operation.job
        if (job == null) {
            operation.stage.value = TaskStage.Terminal
            UpdateTasksDiagnostics.reportCheckAllOutcome(reporter, CHECK_ALL_TASK_KEY, operation, TaskOutcome.Cancelled)
            if (checkAllOperation === operation) checkAllOperation = null
            operation.outcome.complete(TaskOutcome.Cancelled)
            return
        }
        job.cancel()
        operation.stopSupervisorJob = stopSupervisor.launchCheckAllStopSupervisor(CHECK_ALL_TASK_KEY, operation)
    }

    private fun stopWindowIfNobodyWaits(op: WindowOperation) {
        if (op.outcome.isCompleted || op.stopRequested || op.hasWaiters()) return
        scope.launch {
            registryMutex.withLock {
                if (!op.outcome.isCompleted && !op.stopRequested && !op.hasWaiters()) requestWindowStopLocked(op)
            }
        }
    }

    private fun stopCheckAllIfNobodyWaits(op: CheckAllOperation) {
        if (op.outcome.isCompleted || op.stopRequested || op.hasWaiters()) return
        scope.launch {
            registryMutex.withLock {
                if (!op.outcome.isCompleted && !op.stopRequested && !op.hasWaiters()) requestCheckAllStopLocked(op)
            }
        }
    }

    private fun nextOperationId(): String = "update-task-${nextOperationNumber++}"

    private fun upToDateOutcome(): TaskOutcome.Completed<UpdateCheckResult> = UpdateTasksHelper.upToDateOutcome()

    private fun zombieEgress(host: String): NetworkEgress = UpdateTasksHelper.zombieEgress(host)

    private fun immediateFailedHandle(failure: TaskFailure): TaskHandle<UpdateSummary> = UpdateTasksHelper.immediateFailedHandle(failure)

    private class AttemptExecution(
        val outcome: WindowCheckOutcome? = null,
        val unexpectedError: Throwable? = null,
        val crashed: Boolean = false,
    )

    companion object {
        const val DEFAULT_IN_FLIGHT_CAP = 6
        const val DEFAULT_MAX_DEFER_RETRIES = 6
        const val DEFAULT_MAX_WAIT_SIGNAL_RETRIES = 12
        const val DEFAULT_STOP_CONFIRM_TIMEOUT_MS = 5_000L
        const val DEFAULT_ZOMBIE_L1_WAIT_MS = 2_000L
        const val DEFAULT_ZOMBIE_L2_WAIT_MS = 6_000L
        const val DEFAULT_SLOW_HEARTBEAT_INTERVAL_MS = 2_000L
        const val DEFAULT_ZERO_PROGRESS_TIMEOUT_MS = 45_000L
        const val DEFAULT_MANUAL_CHECK_ALL_COOLDOWN_MS = 4_000L
        const val DEFAULT_AUTO_CHECK_ALL_FAILURE_BACKOFF_MS = 180_000L

        private const val MAX_DEFER_JITTER_EXCLUSIVE_MS = 51L
        private const val CHECK_ALL_TASK_KEY = "update-check-all"
        private const val NETWORK_CONTEXT_OWNER = "UpdateTasks"
    }
}
