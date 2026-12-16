package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import kotlin.coroutines.CoroutineContext

// Single-entry coordinator for named update-check operations. Per-package Join, demand escalation,
// stop supervision, and checkAll rules live here; network queueing and fairness live in NetworkGateway.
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
    private val pendingReplacementTimeoutMs: Long = DEFAULT_PENDING_REPLACEMENT_TIMEOUT_MS,
    private val stopConfirmTimeoutMs: Long = DEFAULT_STOP_CONFIRM_TIMEOUT_MS,
    private val zeroProgressTimeoutMs: Long = DEFAULT_ZERO_PROGRESS_TIMEOUT_MS,
    private val manualCheckAllCooldownMs: Long = DEFAULT_MANUAL_CHECK_ALL_COOLDOWN_MS,
    private val autoCheckAllFailureBackoffMs: Long = DEFAULT_AUTO_CHECK_ALL_FAILURE_BACKOFF_MS,
    private val beforeCheckAllRefreshGate: suspend () -> Unit = {},
    private val afterCheckAllRefreshGateClosed: suspend () -> Unit = {},
    private val afterCheckAllParkSubscription: suspend () -> Unit = {},
) : UpdateTasks {
    private val registryMutex = Mutex()
    private val effectiveInFlightCapProvider: () -> Int = {
        UpdateTasksHelper.resolveDynamicInFlightCap(inFlightCap, gateway)
    }
    private val checkAllRunner =
        CheckAllRunner(
            inFlightCapProvider = effectiveInFlightCapProvider,
            zeroProgressTimeoutMs = zeroProgressTimeoutMs,
            enabledPackages = enabledPackages,
            reporter = reporter,
            sourceEffectiveCap = { key -> UpdateTasksHelper.resolveSourceEffectiveCap(key, gateway) },
            isTargetFrozen = { target -> gateway?.isAuthFreezeBlocking(targetEgress(target)) == true },
            beforeRefreshGateCheck = beforeCheckAllRefreshGate,
            afterRefreshGateClosed = afterCheckAllRefreshGateClosed,
            gateway = gateway,
            isSourceSuspended = { key -> UpdateTasksHelper.isSourceSuspended(key, gateway) },
            afterParkSubscription = afterCheckAllParkSubscription,
        )
    private val stopSupervisor =
        UpdateTaskStopSupervisor(
            scope = scope,
            registryMutex = registryMutex,
            reporter = reporter,
            logger = logger,
            stopConfirmTimeoutMs = stopConfirmTimeoutMs,
        )
    private val windows = mutableMapOf<String, WindowSlot>()
    private var checkAllOperation: CheckAllOperation? = null
    private var nextOperationNumber = 1L
    private var manualCooldownUntilMs: Long? = null
    private var autoFailureBackoffUntilMs: Long? = null

    override suspend fun checkWindow(
        packageName: String,
        demand: TaskDemand,
        userInitiated: Boolean,
    ): TaskHandle<UpdateCheckResult> {
        val handle =
            registryMutex.withLock {
                registerWindowLocked(packageName, demand, userInitiated, parent = null)
            }
        reevaluateAfterRegistration(handle)
        return handle
    }

    override suspend fun checkAll(
        demand: TaskDemand,
        userInitiated: Boolean,
    ): TaskHandle<UpdateSummary> {
        var waitedForPreviousRun = false
        while (true) {
            val registration =
                registryMutex.withLock {
                    val running = checkAllOperation
                    when {
                        running != null && running.isActive() && running.acceptingRefresh -> {
                            if (userInitiated) {
                                gateway?.clearIceBreakScope(running.operationId)
                            }
                            val ticket = running.addWaiter(demand, userInitiated)
                            running.refreshPackagesSignal.trySend(Unit)
                            CheckAllRegistration(handle = AllTaskHandle(running, ticket, ::stopCheckAllIfNobodyWaits))
                        }

                        running != null && running.isActive() -> {
                            if (userInitiated) {
                                gateway?.clearIceBreakScope(running.operationId)
                            }
                            CheckAllRegistration(waitFor = running)
                        }

                        else -> {
                            CheckAllRegistration(
                                handle =
                                    startOrRejectCheckAllLocked(
                                        demand = demand,
                                        userInitiated = userInitiated,
                                        bypassCooldown = waitedForPreviousRun,
                                    ),
                            )
                        }
                    }
                }
            val waitFor = registration.waitFor
            if (waitFor != null) {
                waitedForPreviousRun = true
                waitFor.outcome.await()
                continue
            }
            val handle = registration.handle ?: error("checkAll registration produced no handle")
            reevaluateAfterRegistration(handle)
            return handle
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
        }
    }

    private fun startOrRejectCheckAllLocked(
        demand: TaskDemand,
        userInitiated: Boolean,
        bypassCooldown: Boolean = false,
    ): TaskHandle<UpdateSummary> {
        val nowMs = monotonicClock.nowMs()
        val blockedUntil =
            if (bypassCooldown) {
                null
            } else if (userInitiated) {
                manualCooldownUntilMs?.takeIf { nowMs < it }
            } else {
                autoFailureBackoffUntilMs?.takeIf { nowMs < it }
            }
        return if (blockedUntil != null) {
            val detail = if (userInitiated) "manualCooldown" else "autoFailureBackoff"
            val failure = TaskFailure(FailureCode.CooldownActive, blockedUntil - nowMs, detail)
            UpdateTasksDiagnostics.reportCheckAllRejected(
                reporter = reporter,
                taskKey = CHECK_ALL_TASK_KEY,
                operationId = nextOperationId(),
                demand = demand,
                userInitiated = userInitiated,
                failure = failure,
            )
            immediateFailedHandle(failure)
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
    ): WindowHandle {
        val slot = windows.getOrPut(packageName) { WindowSlot() }
        val current = slot.current
        return when {
            current == null || current.outcome.isCompleted -> {
                val op = WindowOperation(packageName, nextOperationId())
                val ticket = op.addWaiter(demand, userInitiated, parent)
                slot.current = op
                launchWindowAttempt(op)
                WindowHandle(op, ticket, ::stopWindowIfNobodyWaits)
            }

            current.stopRequested -> {
                val existingPending = slot.pending?.takeIf { !it.outcome.isCompleted && !it.stopRequested }
                val replacement =
                    existingPending
                        ?: WindowOperation(packageName, nextOperationId()).also { created ->
                            slot.pending = created
                            created.promotionJob =
                                scope.launch {
                                    val exited =
                                        withTimeoutOrNull(pendingReplacementTimeoutMs) {
                                            current.outcome.await()
                                            true
                                        } == true
                                    if (!exited) {
                                        registryMutex.withLock {
                                            if (slot.pending === created && !created.outcome.isCompleted) {
                                                UpdateTasksDiagnostics.reportFallback(
                                                    reporter = reporter,
                                                    fallbackKind = "ZombieResourceStuck",
                                                    severity = DiagnosticSeverity.WARN,
                                                    taskKey = created.taskKey,
                                                    operationId = created.operationId,
                                                    parentOperationId = created.parentOperationId,
                                                    detailCode = FailureCode.ResourceStuck.wireName,
                                                    outcome = "failed",
                                                    stage = created.stage.value.wireName,
                                                    extraData =
                                                        mapOf("timeoutMs" to pendingReplacementTimeoutMs.toString()),
                                                )
                                                finishWindowOperationLocked(
                                                    created,
                                                    TaskOutcome.Failed(
                                                        TaskFailure(FailureCode.ResourceStuck, detail = "zombieStuck"),
                                                    ),
                                                )
                                            }
                                        }
                                    }
                                }
                        }
                WindowHandle(replacement, replacement.addWaiter(demand, userInitiated, parent), ::stopWindowIfNobodyWaits)
            }

            else -> {
                val ticket = current.addWaiter(demand, userInitiated, parent)
                WindowHandle(current, ticket, ::stopWindowIfNobodyWaits)
            }
        }
    }

    private fun launchWindowAttempt(op: WindowOperation) {
        if (op.stopRequested || op.outcome.isCompleted) return
        op.ranAtLeastOnce = true
        val job = scope.launch { executeWindowAttempt(op) }
        op.runningAttemptJob = job
        job.invokeOnCompletion { cause ->
            if (!op.outcome.isCompleted && (op.stopRequested || cause != null)) {
                scope.launch {
                    registryMutex.withLock {
                        if (op.outcome.isCompleted) return@withLock
                        if (op.stopRequested) {
                            finishWindowOperationLocked(op, TaskOutcome.Cancelled)
                        } else if (cause != null) {
                            finishWindowOperationLocked(
                                op,
                                TaskOutcome.Failed(
                                    TaskFailure(FailureCode.Unexpected, detail = cause::class.simpleName),
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun executeWindowAttempt(op: WindowOperation) {
        val demandAtRun = op.effectiveDemand()
        val userInitiatedAtRun = op.isUserInitiated()
        op.demandAtRun = demandAtRun
        op.userInitiatedAtRun = userInitiatedAtRun
        val attemptContext = currentCoroutineContext()
        val request =
            WindowCheckRequest(
                packageName = op.packageName,
                operationId = op.operationId,
                parentOperationId = op.parentOperationId,
                demand = demandAtRun,
                userInitiated = userInitiatedAtRun,
                demandProvider = { op.effectiveDemand() },
                userInitiatedProvider = { op.isUserInitiated() },
                onWait = { reason -> applyWindowWaitStage(op, attemptContext, reason) },
                onGranted = { applyWindowGrantedStage(op, attemptContext) },
            )
        val runResult = invokeChecker(op, request)
        settleWindowAttempt(op, runResult)
    }

    private fun applyWindowWaitStage(
        op: WindowOperation,
        attemptContext: CoroutineContext,
        reason: TaskWaitReason,
    ) {
        if (op.stopRequested || op.outcome.isCompleted || !attemptContext.isActive) return
        op.stage.value = TaskStage.Queued(reason)
    }

    private fun applyWindowGrantedStage(
        op: WindowOperation,
        attemptContext: CoroutineContext,
    ) {
        if (op.stopRequested || op.outcome.isCompleted || !attemptContext.isActive) return
        op.stage.value = TaskStage.Running(completedCount = 0, totalCount = 1)
    }

    private suspend fun invokeChecker(
        op: WindowOperation,
        request: WindowCheckRequest,
    ): AttemptExecution =
        try {
            if (op.stopRequested) {
                AttemptExecution()
            } else {
                val outcome =
                    withContext(
                        BackgroundRequest { op.effectiveDemand() != TaskDemand.ForegroundNeeded },
                    ) {
                        checker.check(request)
                    }
                AttemptExecution(outcome = outcome)
            }
        } catch (e: CancellationException) {
            if (op.stopRequested) {
                AttemptExecution()
            } else {
                // A checker that cancels its own attempt without a stop request must still settle
                // explicitly instead of leaving the operation and its callers hanging forever.
                AttemptExecution(unexpectedError = e, crashed = true)
            }
        } catch (e: Exception) {
            logger.error("Update check failed for ${op.packageName}", e)
            AttemptExecution(unexpectedError = e, crashed = true)
        }

    private suspend fun settleWindowAttempt(
        op: WindowOperation,
        runResult: AttemptExecution,
    ) {
        withContext(NonCancellable) {
            registryMutex.withLock {
                op.runningAttemptJob = null
                handleAttemptFinishedLocked(op, runResult.outcome, runResult.unexpectedError)
            }
        }
    }

    private fun handleAttemptFinishedLocked(
        op: WindowOperation,
        outcome: WindowCheckOutcome?,
        unexpectedError: Throwable?,
    ) {
        if (op.stopRequested) {
            finishWindowOperationLocked(op, TaskOutcome.Cancelled)
            return
        }
        if (unexpectedError != null) {
            finishWindowOperationLocked(
                op,
                TaskOutcome.Failed(TaskFailure(FailureCode.Unexpected, detail = unexpectedError::class.simpleName)),
            )
            return
        }
        when (outcome) {
            null -> finishWindowOperationLocked(op, TaskOutcome.Cancelled)

            is WindowCheckOutcome.Completed -> finishWindowOperationLocked(op, TaskOutcome.Completed(outcome.result))

            WindowCheckOutcome.PackageNotTracked,
            WindowCheckOutcome.CheckDisabled,
            -> finishWindowOperationLocked(op, upToDateOutcome())

            is WindowCheckOutcome.Failed -> finishWindowOperationLocked(op, TaskOutcome.Failed(outcome.failure))
        }
    }

    private fun finishWindowOperationLocked(
        op: WindowOperation,
        result: TaskOutcome<UpdateCheckResult>,
    ) {
        if (op.outcome.isCompleted) return
        op.cancelAuxiliaryJobs()
        op.stage.value = TaskStage.Terminal
        UpdateTasksDiagnostics.reportWindowOutcome(reporter, op, result)
        val slot = windows[op.packageName]
        if (slot != null) {
            when {
                slot.current === op && slot.pending == null -> {
                    windows.remove(op.packageName)
                }

                slot.current === op && slot.pending != null -> {
                    val nextOp = slot.pending!!
                    slot.pending = null
                    nextOp.cancelAuxiliaryJobs()
                    if (!nextOp.stopRequested && !nextOp.outcome.isCompleted && nextOp.hasWaiters()) {
                        slot.current = nextOp
                        launchWindowAttempt(nextOp)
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
    }

    private fun requestWindowStopLocked(op: WindowOperation) {
        if (op.outcome.isCompleted || op.stopRequested) return
        op.stopRequested = true
        val running = op.runningAttemptJob
        if (running == null) {
            UpdateTasksDiagnostics.reportStop(
                reporter = reporter,
                taskKey = op.taskKey,
                operationId = op.operationId,
                parentOperationId = op.parentOperationId,
                outcome = "stopRequested",
                stage = op.stage.value,
            )
            finishWindowOperationLocked(op, TaskOutcome.Cancelled)
        } else {
            op.stage.value = TaskStage.Stopping
            UpdateTasksDiagnostics.reportStop(
                reporter = reporter,
                taskKey = op.taskKey,
                operationId = op.operationId,
                parentOperationId = op.parentOperationId,
                outcome = "stopRequested",
                stage = op.stage.value,
            )
            running.cancel()
            op.stopSupervisorJob = stopSupervisor.launchWindowStopSupervisor(op)
        }
    }

    @Suppress("LongMethod")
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
                        onStageChange = { stage ->
                            registryMutex.withLock {
                                operation.updateStageIfActive(stage)
                            }
                        },
                        closeRefreshGate = { closeCheckAllRefreshGate(operation) },
                        isUserInitiated = { operation.isUserInitiated() },
                        registerChild = { target ->
                            val handle =
                                registryMutex.withLock {
                                    registerWindowLocked(
                                        packageName = target.packageName,
                                        demand = operation.effectiveDemand(),
                                        userInitiated = operation.isUserInitiated(),
                                        parent = operation,
                                    )
                                }
                            reevaluateAfterRegistration(handle)
                            handle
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
                    operation.acceptingRefresh = false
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
        UpdateTasksDiagnostics.reportStop(
            reporter = reporter,
            taskKey = CHECK_ALL_TASK_KEY,
            operationId = operation.operationId,
            parentOperationId = null,
            outcome = "stopRequested",
            stage = operation.stage.value,
        )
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

    private fun targetEgress(target: PackageTarget): NetworkEgress =
        NetworkEgress(
            host = if (target.channelKey == "github") UpdateEgress.GITHUB_HOST else target.channelKey,
            credentialGroup = target.channelKey,
            trafficClass = NetworkTrafficClass.Metadata,
            source = NetworkSource.UpdateCheck,
        )

    private fun immediateFailedHandle(failure: TaskFailure): TaskHandle<UpdateSummary> = UpdateTasksHelper.immediateFailedHandle(failure)

    private suspend fun <T> reevaluateAfterRegistration(handle: TaskHandle<T>) {
        var registered = false
        try {
            gateway?.reevaluateWaiters()
            registered = true
        } finally {
            if (!registered) handle.detachWait()
        }
    }

    private suspend fun closeCheckAllRefreshGate(operation: CheckAllOperation): Boolean =
        registryMutex.withLock {
            when {
                operation.stopRequested -> {
                    operation.acceptingRefresh = false
                    false
                }

                operation.refreshPackagesSignal.tryReceive().isSuccess -> {
                    true
                }

                else -> {
                    operation.acceptingRefresh = false
                    false
                }
            }
        }

    private class CheckAllRegistration(
        val handle: TaskHandle<UpdateSummary>? = null,
        val waitFor: CheckAllOperation? = null,
    )

    private class AttemptExecution(
        val outcome: WindowCheckOutcome? = null,
        val unexpectedError: Throwable? = null,
        val crashed: Boolean = false,
    )

    companion object {
        const val DEFAULT_IN_FLIGHT_CAP = 6
        const val DEFAULT_PENDING_REPLACEMENT_TIMEOUT_MS = 8_000L
        const val DEFAULT_STOP_CONFIRM_TIMEOUT_MS = 5_000L
        const val DEFAULT_ZERO_PROGRESS_TIMEOUT_MS = 45_000L
        const val DEFAULT_MANUAL_CHECK_ALL_COOLDOWN_MS = 4_000L
        const val DEFAULT_AUTO_CHECK_ALL_FAILURE_BACKOFF_MS = 180_000L

        private const val CHECK_ALL_TASK_KEY = "update-check-all"
    }
}
