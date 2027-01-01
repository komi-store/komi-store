package zed.rainxch.core.domain.scheduling

import zed.rainxch.core.domain.diagnostics.DiagnosticComponent
import zed.rainxch.core.domain.diagnostics.DiagnosticEvent
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity

data class UpdateTaskOutcomeEvent(
    override val outcome: String,
    override val severity: DiagnosticSeverity,
    val taskKey: String,
    val demand: String,
    val userInitiated: Boolean = false,
    val failureCode: String? = null,
    val completedEntries: Int? = null,
    val failedEntries: Int? = null,
    val cancelledEntries: Int? = null,
    override val operationId: String,
    override val parentOperationId: String? = null,
    override val stage: String? = null,
    override val reasonCode: String? = null,
) : DiagnosticEvent {
    override val eventName: String = "update.taskOutcome"
    override val component: DiagnosticComponent = DiagnosticComponent.UPDATE
    override val attemptId: String? = null
    override val data: Map<String, String> =
        buildMap {
            put("taskKey", taskKey)
            put("demand", demand)
            if (userInitiated) put("userInitiated", "true")
            failureCode?.let { put("failureCode", it) }
            completedEntries?.let { put("completedEntries", it.toString()) }
            failedEntries?.let { put("failedEntries", it.toString()) }
            cancelledEntries?.let { put("cancelledEntries", it.toString()) }
        }
}
