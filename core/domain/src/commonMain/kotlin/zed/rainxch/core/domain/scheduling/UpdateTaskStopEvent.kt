package zed.rainxch.core.domain.scheduling

import zed.rainxch.core.domain.diagnostics.DiagnosticComponent
import zed.rainxch.core.domain.diagnostics.DiagnosticEvent
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity

data class UpdateTaskStopEvent(
    override val outcome: String,
    override val severity: DiagnosticSeverity,
    val taskKey: String,
    val waitMs: Long? = null,
    override val operationId: String,
    override val parentOperationId: String? = null,
    override val stage: String? = null,
    override val attemptId: String? = null,
    override val reasonCode: String? = null,
) : DiagnosticEvent {
    override val eventName: String = "update.taskStop"
    override val component: DiagnosticComponent = DiagnosticComponent.UPDATE
    override val data: Map<String, String> =
        buildMap {
            put("taskKey", taskKey)
            waitMs?.let { put("waitMs", it.toString()) }
        }
}
