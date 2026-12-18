package zed.rainxch.core.domain.scheduling

import zed.rainxch.core.domain.diagnostics.DiagnosticComponent
import zed.rainxch.core.domain.diagnostics.DiagnosticEvent
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity

// Reused for scheduled lifecycle/transition diagnostics (both INFO and WARN). Fallback reports
// still use WARN/ERROR; lifecycle events may use INFO so they remain visible in normal captures.
data class SchedulingFallbackEvent(
    val fallbackKind: String,
    override val severity: DiagnosticSeverity,
    override val outcome: String = "recovered",
    val host: String? = null,
    val taskKey: String? = null,
    val detailCode: String? = null,
    override val operationId: String? = null,
    override val parentOperationId: String? = null,
    override val stage: String? = null,
    override val attemptId: String? = null,
    override val reasonCode: String? = fallbackKind,
    val extraData: Map<String, String> = emptyMap(),
) : DiagnosticEvent {
    init {
        require(severity.rank >= DiagnosticSeverity.INFO.rank) {
            "SchedulingFallbackEvent requires INFO, WARN or ERROR severity, was $severity"
        }
    }

    override val eventName: String = "scheduling.fallback"
    override val alwaysRecord: Boolean get() = true
    override val component: DiagnosticComponent = DiagnosticComponent.UPDATE
    override val data: Map<String, String> =
        buildMap {
            put("fallbackKind", fallbackKind)
            host?.let { put("host", it) }
            taskKey?.let { put("taskKey", it) }
            detailCode?.let { put("detailCode", it) }
            putAll(extraData)
        }
}
