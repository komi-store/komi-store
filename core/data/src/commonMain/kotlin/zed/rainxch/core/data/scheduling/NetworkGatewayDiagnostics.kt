package zed.rainxch.core.data.scheduling

import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.scheduling.NetworkAdmissionOutcome
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent

// Centralized structured diagnostic reporting for DefaultNetworkGateway.
internal object NetworkGatewayDiagnostics {
    @Suppress("LongParameterList")
    fun reportAdmission(
        reporter: DiagnosticReporter,
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        config: NetworkGatewayConfig,
        pool: String,
        activePermits: Int,
        cap: Int,
        admission: NetworkGateway.Admission,
        severity: DiagnosticSeverity,
        channelState: String? = null,
        rolledBack: Boolean = false,
    ) {
        val fields = extractAdmissionFields(admission)
        reporter.report(
            NetworkAdmissionOutcome(
                outcome = fields.outcome,
                severity = severity,
                host = GatewayNetworkRunner.sanitizeDiagnosticHost(egress.host),
                credentialGroup = egress.credentialGroup,
                trafficClass = egress.trafficClass.name,
                source = egress.source.name,
                activePermits = activePermits,
                globalCap = cap,
                configVersion = config.version,
                pool = pool,
                decision = fields.decision,
                channelState = channelState,
                failureCode = fields.failureCode,
                deferUntilMonotonicMs = fields.deferUntilMs,
                userInitiated = context.userInitiated,
                waitReason = fields.waitReason,
                rolledBack = rolledBack,
                operationId = context.operationId,
                parentOperationId = context.parentOperationId,
                stage = "network-admission",
                attemptId = context.attemptId,
                reasonCode = fields.reasonCode,
            ),
        )
    }

    fun reportAuthFreezeLifecycle(
        reporter: DiagnosticReporter,
        freezeId: Long,
        acquired: Boolean,
        activeControlCount: Int,
        config: NetworkGatewayConfig,
    ) {
        reporter.report(
            NetworkAdmissionOutcome(
                outcome = if (acquired) "authFreezeAcquired" else "authFreezeReleased",
                severity = DiagnosticSeverity.INFO,
                host = "api.github.com",
                credentialGroup = "auth-freeze",
                trafficClass = NetworkTrafficClass.AuthControl.name,
                source = NetworkSource.Auth.name,
                pool = "control",
                decision = if (acquired) "fenceAcquired" else "fenceReleased",
                activePermits = activeControlCount,
                globalCap = config.controlPoolMaxConcurrent,
                configVersion = config.version,
                operationId = "auth-freeze-$freezeId",
                stage = "auth-freeze",
            ),
        )
    }

    fun reportFallback(
        reporter: DiagnosticReporter,
        fallbackKind: String,
        severity: DiagnosticSeverity,
        outcome: String = "recovered",
        host: String? = null,
        detailCode: String? = null,
        operationId: String? = null,
        parentOperationId: String? = null,
        stage: String? = null,
        extraData: Map<String, String> = emptyMap(),
    ) {
        reporter.report(
            SchedulingFallbackEvent(
                fallbackKind = fallbackKind,
                severity = severity,
                outcome = outcome,
                host = host?.let { GatewayNetworkRunner.sanitizeDiagnosticHost(it) },
                detailCode = detailCode,
                operationId = operationId,
                parentOperationId = parentOperationId,
                stage = stage,
                extraData = extraData,
            ),
        )
    }

    private fun extractAdmissionFields(admission: NetworkGateway.Admission): AdmissionFields =
        when (admission) {
            is NetworkGateway.Admission.Grant -> {
                AdmissionFields("admitted", "grant", null, null, null, null)
            }

            is NetworkGateway.Admission.FailFast -> {
                AdmissionFields("refused", "failFast", admission.code.wireName, null, admission.reason, admission.reason)
            }

            is NetworkGateway.Admission.SwitchHop -> {
                AdmissionFields("refused", "switchHop", admission.code.wireName, null, admission.reason, admission.reason)
            }

            is NetworkGateway.Admission.DeferUntil -> {
                AdmissionFields("refused", "deferUntil", null, admission.monotonicAtMs, admission.reason, "deferUntil")
            }

            is NetworkGateway.Admission.WaitSignal -> {
                AdmissionFields("refused", "waitSignal", null, null, admission.reason, "waitSignal")
            }
        }

    private class AdmissionFields(
        val outcome: String,
        val decision: String,
        val failureCode: String?,
        val deferUntilMs: Long?,
        val waitReason: String?,
        val reasonCode: String?,
    )
}
