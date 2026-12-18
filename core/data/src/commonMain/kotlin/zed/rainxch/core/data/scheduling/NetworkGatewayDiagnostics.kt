package zed.rainxch.core.data.scheduling

import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.NetworkAdmissionOutcome
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent

// Centralized structured diagnostic reporting for DefaultNetworkGateway and GatewayWaitQueue.
@Suppress("TooManyFunctions")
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

    @Suppress("LongParameterList")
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

    fun reportChannelBanTripped(
        reporter: DiagnosticReporter,
        host: String,
        networkGen: Long,
    ) {
        reportFallback(
            reporter = reporter,
            fallbackKind = "ChannelBanTripped",
            severity = DiagnosticSeverity.WARN,
            outcome = "banned",
            host = host,
            detailCode = "suspended",
            stage = "channel-gate",
            extraData = mapOf("networkGeneration" to networkGen.toString()),
        )
    }

    fun reportChannelProbeSettled(
        reporter: DiagnosticReporter,
        host: String,
        succeeded: Boolean,
        networkGen: Long,
    ) {
        reportFallback(
            reporter = reporter,
            fallbackKind = "ChannelProbeSettled",
            severity = if (succeeded) DiagnosticSeverity.INFO else DiagnosticSeverity.WARN,
            outcome = if (succeeded) "succeeded" else "failed",
            host = host,
            detailCode = if (succeeded) "success" else "failure",
            stage = "channel-probe",
            extraData = mapOf("networkGeneration" to networkGen.toString()),
        )
    }

    fun reportConnectivityVerdict(
        reporter: DiagnosticReporter,
        verdict: ConnectivityJudge.Verdict,
        hostsInWindow: Int,
        networkGen: Long,
    ) {
        val offline = verdict == ConnectivityJudge.Verdict.Offline
        reportFallback(
            reporter = reporter,
            fallbackKind = "ConnectivityVerdictApplied",
            severity = if (offline) DiagnosticSeverity.WARN else DiagnosticSeverity.INFO,
            outcome = if (offline) "offline" else "online",
            detailCode = if (offline) "offline" else "online",
            stage = "connectivity-judge",
            extraData =
                mapOf(
                    "hostsInWindow" to hostsInWindow.toString(),
                    "networkGeneration" to networkGen.toString(),
                ),
        )
    }

    @Suppress("LongParameterList")
    fun reportQueueFallback(
        reporter: DiagnosticReporter,
        fallbackKind: String,
        severity: DiagnosticSeverity,
        outcome: String,
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        stage: String,
        detailCode: String? = null,
        extraData: Map<String, String> = emptyMap(),
    ) {
        reportFallback(
            reporter = reporter,
            fallbackKind = fallbackKind,
            severity = severity,
            outcome = outcome,
            host = egress.host,
            detailCode = detailCode,
            operationId = context.operationId,
            parentOperationId = context.parentOperationId,
            stage = stage,
            extraData = extraData,
        )
    }

    @Suppress("LongParameterList")
    fun reportAndRefuseQueue(
        reporter: DiagnosticReporter,
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        fallbackKind: String,
        severity: DiagnosticSeverity,
        outcome: String,
        stage: String,
        reason: String,
        extraData: Map<String, String>,
    ): NetworkGateway.Admission {
        reportQueueFallback(reporter, fallbackKind, severity, outcome, egress, context, stage, extraData = extraData)
        return NetworkGateway.Admission.FailFast(FailureCode.ResourceStuck, reason = reason)
    }

    fun reportOrphanedSceneWaiterReaped(
        reporter: DiagnosticReporter,
        node: WaiterNode,
        originTicket: SceneTicket,
        activeSlotTicket: SceneTicket?,
    ) {
        reportQueueFallback(
            reporter = reporter,
            fallbackKind = "OrphanedSceneWaiterReaped",
            severity = DiagnosticSeverity.WARN,
            outcome = "reaped",
            egress = node.egress,
            context = node.context,
            stage = if (node.isMedia) "media-queue" else "network-queue",
            detailCode = "orphanedSceneWaiter",
            extraData =
                mapOf(
                    "owner" to node.context.owner,
                    "source" to node.egress.source.name,
                    "originTicket" to "${originTicket.slot.name}|${originTicket.contentKey}",
                    "activeSlotTicket" to (activeSlotTicket?.let { "${it.slot.name}|${it.contentKey}" } ?: "none"),
                ),
        )
    }

    fun reportWaiterStallTimeout(
        reporter: DiagnosticReporter,
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        isMedia: Boolean,
    ): String {
        val reason = if (isMedia) "mediaQueueTimeout" else "queueWaitTimeout"
        reportQueueFallback(
            reporter = reporter,
            fallbackKind = if (isMedia) "MediaQueueStallTimeout" else "QueueStallTimeout",
            severity = DiagnosticSeverity.WARN,
            outcome = "timedOut",
            egress = egress,
            context = context,
            stage = if (isMedia) "media-queue" else "network-queue",
            detailCode = reason,
        )
        return reason
    }

    fun reportConfigRejected(
        reporter: DiagnosticReporter,
        candidateVersion: Int,
    ) = reportFallback(
        reporter,
        "ConfigRejected",
        DiagnosticSeverity.WARN,
        "rejected",
        detailCode = "invalidGatewayConfig",
        extraData = mapOf("candidateVersion" to candidateVersion.toString()),
    )

    fun reportNetworkGenerationAdvanced(
        reporter: DiagnosticReporter,
        reason: String,
        networkGen: Long,
        proxyTypes: String,
    ) = reportFallback(
        reporter,
        "NetworkGenerationAdvanced",
        DiagnosticSeverity.INFO,
        "advanced",
        detailCode = reason,
        stage = "network-gateway",
        extraData = mapOf("networkGeneration" to networkGen.toString(), "proxyTypes" to proxyTypes),
    )

    fun reportSleepWakeCompensation(
        reporter: DiagnosticReporter,
        deltaMs: Long,
        networkGen: Long,
    ) = reportFallback(
        reporter,
        "SleepWakeCompensation",
        DiagnosticSeverity.WARN,
        "compensated",
        stage = "monotonic-clock",
        extraData = mapOf("deltaMs" to deltaMs.toString(), "networkGeneration" to networkGen.toString()),
    )

    fun reportMediaHardFailIsolated(
        reporter: DiagnosticReporter,
        egress: NetworkEgress,
        signal: AdapterSignal.HardFail,
        context: NetworkAttemptContext?,
    ) = reportFallback(
        reporter,
        "MediaHardFailIsolated",
        DiagnosticSeverity.WARN,
        "isolated",
        egress.host,
        signal.reason,
        context?.operationId,
        context?.parentOperationId,
        "network-signal",
        mapOf("isConnectivityError" to signal.isConnectivityError.toString()),
    )

    @Suppress("LongParameterList")
    fun reportGatewayAdmission(
        gateway: DefaultNetworkGateway,
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        pool: String,
        decision: NetworkGateway.Admission,
        recordWaitEvent: Boolean,
        channelState: String? = null,
        severityOverride: DiagnosticSeverity? = null,
    ) {
        if (egress.trafficClass == NetworkTrafficClass.MediaProbe && decision is NetworkGateway.Admission.Grant) return
        val isWaitOrDefer = decision is NetworkGateway.Admission.WaitSignal || decision is NetworkGateway.Admission.DeferUntil
        if (isWaitOrDefer && !recordWaitEvent) return
        val cfg = gateway.configState.value
        val activePermits = if (pool == "control") gateway.ledger.activeControlCount else gateway.ledger.activeGlobalCount()
        val cap = if (pool == "control") cfg.controlPoolMaxConcurrent else cfg.globalMaxConcurrent
        val severity =
            severityOverride ?: when (decision) {
                is NetworkGateway.Admission.Grant, is NetworkGateway.Admission.DeferUntil -> DiagnosticSeverity.INFO
                is NetworkGateway.Admission.WaitSignal -> DiagnosticSeverity.DEBUG
                is NetworkGateway.Admission.FailFast, is NetworkGateway.Admission.SwitchHop -> DiagnosticSeverity.WARN
            }
        reportAdmission(
            gateway.reporter,
            egress,
            context,
            cfg,
            pool,
            activePermits,
            cap,
            decision,
            severity,
            channelState,
            rolledBack = false,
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
