package zed.rainxch.core.domain.scheduling

import zed.rainxch.core.domain.diagnostics.DiagnosticComponent
import zed.rainxch.core.domain.diagnostics.DiagnosticEvent
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity

// Reportable facts for one network attempt without any URL, token or response body.
data class NetworkAdmissionOutcome(
    override val outcome: String,
    override val severity: DiagnosticSeverity,
    val host: String,
    val credentialGroup: String,
    val trafficClass: String,
    val source: String,
    val activePermits: Int,
    val globalCap: Int,
    val configVersion: Int,
    val pool: String = "data",
    val decision: String = outcome,
    val channelState: String? = null,
    val failureCode: String? = null,
    val deferUntilMonotonicMs: Long? = null,
    val userInitiated: Boolean = false,
    val waitReason: String? = null,
    val rolledBack: Boolean = false,
    override val operationId: String?,
    override val parentOperationId: String? = null,
    override val stage: String? = null,
    override val attemptId: String? = null,
    override val reasonCode: String? = null,
) : DiagnosticEvent {
    override val eventName: String = "network.admission"
    override val component: DiagnosticComponent = DiagnosticComponent.UPDATE
    override val data: Map<String, String> =
        buildMap {
            put("host", host)
            put("credentialGroup", credentialGroup)
            put("trafficClass", trafficClass)
            put("source", source)
            put("pool", pool)
            put("decision", decision)
            put("activePermits", activePermits.toString())
            put("globalCap", globalCap.toString())
            put("configVersion", configVersion.toString())
            if (userInitiated) put("userInitiated", "true")
            channelState?.let { put("channelState", it) }
            failureCode?.let { put("failureCode", it) }
            deferUntilMonotonicMs?.let { put("deferUntilMonotonicMs", it.toString()) }
            waitReason?.let { put("waitReason", it) }
            if (rolledBack) put("rolledBack", "true")
        }
}
