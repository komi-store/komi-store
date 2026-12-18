package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zed.rainxch.core.data.scheduling.UpdateOperationModels.CheckAllOperation
import zed.rainxch.core.data.scheduling.UpdateOperationModels.WindowOperation
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.scheduling.TaskStage

// Reports stop confirmation timeouts. The gateway owns lease cancellation and zombie accounting.
internal class UpdateTaskStopSupervisor(
    private val scope: CoroutineScope,
    private val registryMutex: Mutex,
    private val reporter: DiagnosticReporter,
    private val logger: KomiStoreLogger,
    private val stopConfirmTimeoutMs: Long,
) {
    fun launchWindowStopSupervisor(op: WindowOperation): Job =
        scope.launch {
            delay(stopConfirmTimeoutMs)
            registryMutex.withLock {
                if (!op.outcome.isCompleted) {
                    logger.warn("Update check ${op.packageName} did not confirm stop within $stopConfirmTimeoutMs ms")
                    reportStopTimeout(
                        taskKey = op.taskKey,
                        operationId = op.operationId,
                        parentOperationId = op.parentOperationId,
                        host = null,
                        stage = op.stage.value,
                    )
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
                    reportStopTimeout(
                        taskKey = checkAllTaskKey,
                        operationId = operation.operationId,
                        parentOperationId = null,
                        host = null,
                        stage = operation.stage.value,
                    )
                }
            }
        }

    private fun reportStopTimeout(
        taskKey: String,
        operationId: String,
        parentOperationId: String?,
        host: String?,
        stage: TaskStage,
    ) {
        UpdateTasksDiagnostics.reportFallback(
            reporter = reporter,
            fallbackKind = "StopTimedOut",
            severity = DiagnosticSeverity.WARN,
            taskKey = taskKey,
            operationId = operationId,
            parentOperationId = parentOperationId,
            host = host,
            detailCode = "taskStopUnconfirmed",
            outcome = "stopping",
            stage = "update-task-stop",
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
}
