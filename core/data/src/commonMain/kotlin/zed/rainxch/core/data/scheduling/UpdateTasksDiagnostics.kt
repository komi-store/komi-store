package zed.rainxch.core.data.scheduling

import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.scheduling.UpdateOperationModels.CheckAllOperation
import zed.rainxch.core.data.scheduling.UpdateOperationModels.WindowOperation
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.TaskStage
import zed.rainxch.core.domain.scheduling.UpdateSummary
import zed.rainxch.core.domain.scheduling.UpdateTaskOutcomeEvent
import zed.rainxch.core.domain.scheduling.UpdateTaskStopEvent

internal object UpdateTasksDiagnostics {
    fun reportWindowOutcome(
        reporter: DiagnosticReporter,
        op: WindowOperation,
        result: TaskOutcome<UpdateCheckResult>,
    ) {
        val failure = (result as? TaskOutcome.Failed)?.error
        if (!op.ranAtLeastOnce) op.captureLiveRequestSnapshot()
        reporter.report(
            UpdateTaskOutcomeEvent(
                outcome = outcomeName(result),
                severity = if (result is TaskOutcome.Failed) DiagnosticSeverity.WARN else DiagnosticSeverity.INFO,
                taskKey = op.taskKey,
                demand =
                    if (op.ranAtLeastOnce) {
                        op.demandAtRun.name.lowercase()
                    } else {
                        op.snapshotDemand().name.lowercase()
                    },
                userInitiated = if (op.ranAtLeastOnce) op.userInitiatedAtRun else op.snapshotUserInitiated(),
                failureCode = failure?.code?.wireName,
                operationId = op.operationId,
                parentOperationId = op.parentOperationId,
                stage = "terminal",
                reasonCode = failure?.reasonCode,
            ),
        )
    }

    fun reportCheckAllOutcome(
        reporter: DiagnosticReporter,
        taskKey: String,
        op: CheckAllOperation,
        result: TaskOutcome<UpdateSummary>,
    ) {
        val summary = (result as? TaskOutcome.Completed)?.value
        val failure = (result as? TaskOutcome.Failed)?.error
        reporter.report(
            UpdateTaskOutcomeEvent(
                outcome = outcomeName(result),
                severity = if (result is TaskOutcome.Failed) DiagnosticSeverity.WARN else DiagnosticSeverity.INFO,
                taskKey = taskKey,
                demand = op.snapshotDemand().name.lowercase(),
                userInitiated = op.snapshotUserInitiated(),
                failureCode = failure?.code?.wireName,
                completedEntries = summary?.completed,
                failedEntries = summary?.failed,
                cancelledEntries = summary?.cancelled,
                operationId = op.operationId,
                parentOperationId = null,
                stage = "terminal",
                reasonCode = failure?.reasonCode,
            ),
        )
    }

    @Suppress("LongParameterList")
    fun reportCheckAllRejected(
        reporter: DiagnosticReporter,
        taskKey: String,
        operationId: String,
        demand: TaskDemand,
        userInitiated: Boolean,
        failure: TaskFailure,
    ) {
        reporter.report(
            UpdateTaskOutcomeEvent(
                outcome = "failed",
                severity = DiagnosticSeverity.WARN,
                taskKey = taskKey,
                demand = demand.name.lowercase(),
                userInitiated = userInitiated,
                failureCode = failure.code.wireName,
                operationId = operationId,
                parentOperationId = null,
                stage = "terminal",
                reasonCode = failure.reasonCode,
            ),
        )
    }

    fun reportStop(
        reporter: DiagnosticReporter,
        taskKey: String,
        operationId: String,
        parentOperationId: String?,
        outcome: String,
        severity: DiagnosticSeverity = DiagnosticSeverity.INFO,
        waitMs: Long? = null,
        stage: TaskStage? = null,
    ) {
        reporter.report(
            UpdateTaskStopEvent(
                outcome = outcome,
                severity = severity,
                taskKey = taskKey,
                waitMs = waitMs,
                operationId = operationId,
                parentOperationId = parentOperationId,
                stage = stage?.wireName,
            ),
        )
    }

    fun reportFallback(
        reporter: DiagnosticReporter,
        fallbackKind: String,
        severity: DiagnosticSeverity,
        taskKey: String,
        operationId: String,
        parentOperationId: String? = null,
        host: String? = null,
        detailCode: String? = null,
        outcome: String = "recovered",
        stage: String? = null,
        extraData: Map<String, String> = emptyMap(),
    ) {
        reporter.report(
            SchedulingFallbackEvent(
                fallbackKind = fallbackKind,
                severity = severity,
                outcome = outcome,
                host = host?.let { GatewayNetworkRunner.sanitizeDiagnosticHost(it) },
                taskKey = taskKey,
                detailCode = detailCode,
                operationId = operationId,
                parentOperationId = parentOperationId,
                stage = stage,
                extraData = extraData,
            ),
        )
    }

    private fun outcomeName(result: TaskOutcome<*>): String =
        when (result) {
            is TaskOutcome.Completed -> "completed"
            is TaskOutcome.Failed -> "failed"
            TaskOutcome.Cancelled -> "cancelled"
        }
}
