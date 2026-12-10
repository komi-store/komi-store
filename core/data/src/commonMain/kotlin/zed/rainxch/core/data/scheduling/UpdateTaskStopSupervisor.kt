package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.scheduling.UpdateOperationModels.CheckAllOperation
import zed.rainxch.core.data.scheduling.UpdateOperationModels.WindowOperation
import zed.rainxch.core.data.scheduling.UpdateOperationModels.WindowSlot
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskOutcome

// Supervises stop confirmation timeouts and L1/L2 zombie recheck handoffs for UpdateTasksImpl.
@Suppress("LongParameterList")
internal class UpdateTaskStopSupervisor(
    private val scope: CoroutineScope,
    private val registryMutex: Mutex,
    private val gateway: NetworkGateway?,
    private val reporter: DiagnosticReporter,
    private val logger: KomiStoreLogger,
    private val stopConfirmTimeoutMs: Long,
    private val zombieL1WaitMs: Long,
    private val zombieL2WaitMs: Long,
) {
    fun launchWindowStopSupervisor(op: WindowOperation): Job =
        scope.launch {
            delay(stopConfirmTimeoutMs)
            var zombieHostToReport: String? = null
            var enterSignal: CompletableDeferred<Unit>? = null
            registryMutex.withLock {
                if (!op.outcome.isCompleted && !op.markedZombie) {
                    op.markedZombie = true
                    val selectedHost = op.currentHost
                    op.zombieHostReported = selectedHost
                    zombieHostToReport = selectedHost
                    if (selectedHost != null) {
                        enterSignal = CompletableDeferred<Unit>().also { op.zombieEnterReported = it }
                    }
                    reportStopTimeout(op.taskKey, op.operationId, op.parentOperationId, selectedHost, op.stage.value)
                    logger.warn("Update check ${op.packageName} did not confirm stop within $stopConfirmTimeoutMs ms")
                }
            }
            zombieHostToReport?.let { host ->
                withContext(NonCancellable) {
                    try {
                        gateway?.reportSignal(
                            egress = UpdateTasksHelper.zombieEgress(host),
                            signal = AdapterSignal.ZombieChanged(delta = 1),
                            context =
                                NetworkAttemptContext(
                                    op.operationId,
                                    NETWORK_CONTEXT_OWNER,
                                    parentOperationId = op.parentOperationId,
                                ),
                        )
                    } finally {
                        enterSignal?.complete(Unit)
                    }
                }
            }
        }

    fun launchCheckAllStopSupervisor(
        checkAllTaskKey: String,
        operation: CheckAllOperation,
    ): Job =
        scope.launch {
            delay(stopConfirmTimeoutMs)
            registryMutex.withLock {
                if (!operation.outcome.isCompleted) {
                    reportStopTimeout(checkAllTaskKey, operation.operationId, null, null, operation.stage.value)
                }
            }
        }

    suspend fun awaitZombieAndPromote(
        oldOp: WindowOperation,
        replacement: WindowOperation,
        windows: MutableMap<String, WindowSlot>,
        enqueueLocked: (WindowOperation) -> Unit,
        finishLocked: (WindowOperation, TaskOutcome<UpdateCheckResult>) -> Unit,
    ) {
        val exitedInL1 =
            withTimeoutOrNull(zombieL1WaitMs) {
                oldOp.outcome.await()
                true
            } == true
        val exited =
            exitedInL1 || withTimeoutOrNull(zombieL2WaitMs) {
                oldOp.outcome.await()
                true
            } == true
        withContext(NonCancellable) {
            registryMutex.withLock {
                replacement.zombieWaitJob = null
                val slot = windows[replacement.packageName]
                val alreadyPromoted = slot?.current === replacement
                if (alreadyPromoted || replacement.stopRequested || replacement.outcome.isCompleted) {
                    return@withLock
                }
                if (!exited && slot?.pending === replacement && !oldOp.outcome.isCompleted) {
                    UpdateTasksDiagnostics.reportFallback(
                        reporter = reporter,
                        fallbackKind = "ZombieResourceStuck",
                        severity = DiagnosticSeverity.WARN,
                        taskKey = replacement.taskKey,
                        operationId = replacement.operationId,
                        parentOperationId = replacement.parentOperationId,
                        detailCode = FailureCode.ResourceStuck.wireName,
                        outcome = "failed",
                        stage = replacement.stage.value.wireName,
                        extraData = mapOf("l1Ms" to zombieL1WaitMs.toString(), "l2Ms" to zombieL2WaitMs.toString()),
                    )
                    finishLocked(
                        replacement,
                        TaskOutcome.Failed(TaskFailure(FailureCode.ResourceStuck, detail = "zombieStuck")),
                    )
                } else {
                    val isPendingInSlot = slot != null && slot.pending === replacement
                    val currentExited = slot?.current === oldOp || slot?.current == null
                    if (isPendingInSlot && currentExited) {
                        slot.current = replacement
                        slot.pending = null
                        enqueueLocked(replacement)
                    }
                }
            }
        }
    }

    private fun reportStopTimeout(
        taskKey: String,
        operationId: String,
        parentOperationId: String?,
        host: String?,
        stage: zed.rainxch.core.domain.scheduling.TaskStage,
    ) {
        UpdateTasksDiagnostics.reportFallback(
            reporter = reporter,
            fallbackKind = "StopTimedOut",
            severity = DiagnosticSeverity.WARN,
            taskKey = taskKey,
            operationId = operationId,
            parentOperationId = parentOperationId,
            host = host,
            outcome = "stopping",
            stage = stage.wireName,
            extraData = mapOf("waitMs" to stopConfirmTimeoutMs.toString()),
        )
        UpdateTasksDiagnostics.reportStop(
            reporter = reporter,
            taskKey = taskKey,
            operationId = operationId,
            parentOperationId = parentOperationId,
            outcome = "stopWaitTimedOut",
            severity = DiagnosticSeverity.WARN,
            waitMs = stopConfirmTimeoutMs,
            stage = stage,
        )
    }

    private companion object {
        const val NETWORK_CONTEXT_OWNER = "UpdateTasks"
    }
}
