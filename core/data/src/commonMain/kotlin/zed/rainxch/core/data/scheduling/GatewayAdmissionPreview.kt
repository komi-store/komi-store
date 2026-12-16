@file:Suppress("MatchingDeclarationName")

package zed.rainxch.core.data.scheduling

import zed.rainxch.core.domain.scheduling.FailureCode

internal data class DataCapacityAssessment(
    val pool: DataPoolKind,
    val windowKey: String,
    val requestsPerWindow: Int,
    val requestWindowMs: Long,
    val blocked: GatewayBucketLedger.BlockedBucket?,
    val previewRequestWindowDeferUntilMs: Long?,
)

// Single read-only capacity judgement shared by real admission and queue wake previews so the two
// paths cannot drift; callers must hold the gateway mutex.
@Suppress("LongParameterList")
internal fun DefaultNetworkGateway.assessDataCapacityLocked(
    egress: NetworkEgress,
    context: NetworkAttemptContext,
    config: NetworkGatewayConfig,
    effectiveHostCap: Int,
    nowMs: Long,
): DataCapacityAssessment {
    val pool = GatewayPoolLedger.resolvePool(egress.trafficClass, context.effectiveDemand())
    val dynamicProfile = dynamicRegistry.profileForSourceKey(egress.sourceKey)
    val declaredSourceCap = dynamicProfile?.maxConcurrent ?: config.sourceKeyCap(egress.sourceKey)
    val effectiveSourceCap = minOf(declaredSourceCap, effectiveHostCap)
    val windowKey = dynamicProfile?.sourceKey ?: egress.credentialGroup
    val requestsPerWindow = dynamicProfile?.requestsPerWindow ?: config.requestsPerWindow
    val requestWindowMs = dynamicProfile?.requestWindowMs ?: config.requestWindowMs
    val blocked =
        ledger.checkDataCapacity(
            egress = egress,
            pool = pool,
            config = config,
            effectiveHostCap = effectiveHostCap,
            effectiveSourceCap = effectiveSourceCap,
        )
    val deferUntilMs =
        ledger.previewRequestWindowDeferUntil(
            windowKey = windowKey,
            nowMs = nowMs,
            requestsPerWindow = requestsPerWindow,
            requestWindowMs = requestWindowMs,
        )
    return DataCapacityAssessment(
        pool = pool,
        windowKey = windowKey,
        requestsPerWindow = requestsPerWindow,
        requestWindowMs = requestWindowMs,
        blocked = blocked,
        previewRequestWindowDeferUntilMs = deferUntilMs,
    )
}

// Read-only admission preview used by GatewayWaitQueue's wake selection. It must never reserve
// buckets, consume a request-window slot, or commit ice-break state; the woken waiter re-enters
// DefaultNetworkGateway.admitLocked and performs the real admission atomically.
@Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
internal fun DefaultNetworkGateway.classifyWaiterLocked(node: WaiterNode): WaitAdmission {
    val egress = node.egress
    val context = node.context
    val nowMs = monotonicClock.nowMs()
    val config = configState.value
    if (!context.isComplete) return WaitAdmission.WakeNow
    if (egress.trafficClass == NetworkTrafficClass.AuthControl) {
        return if (ledger.activeControlCount < config.controlPoolMaxConcurrent) {
            WaitAdmission.Grantable(
                controlPool = true,
                priority = context.effectiveDemand().priority,
            )
        } else {
            WaitAdmission.Skip
        }
    }
    if (previewHardPreconditionRefusalLocked(egress, context, config) != null) {
        return WaitAdmission.WakeNow
    }

    val canBreakHost = connectivity.canIceBreak(context, egress.host)
    val gateRequest =
        ChannelGate.AdmitRequest(
            host = egress.host,
            baseCap = config.hostCap(egress.host),
            nowMs = nowMs,
            userInitiated = canBreakHost,
            demand = context.effectiveDemand(),
            source = egress.source,
        )
    val allow =
        when (val check = channelGate.previewAdmit(gateRequest)) {
            is ChannelGate.AdmitCheck.Allow -> check
            else -> return WaitAdmission.WakeNow
        }
    previewCooldownDecisionLocked(egress, context, nowMs, canBreakHost)?.let { refusal ->
        return when (refusal) {
            is NetworkGateway.Admission.DeferUntil -> WaitAdmission.Defer(refusal.monotonicAtMs)

            is NetworkGateway.Admission.WaitSignal -> WaitAdmission.Skip

            is NetworkGateway.Admission.FailFast,
            is NetworkGateway.Admission.SwitchHop,
            -> WaitAdmission.WakeNow

            is NetworkGateway.Admission.Grant -> WaitAdmission.Skip
        }
    }
    if (cooldownAndFreeze.isAuthFrozenFor(egress)) return WaitAdmission.Skip

    val demand = context.effectiveDemand()
    val capacity =
        assessDataCapacityLocked(
            egress = egress,
            context = context,
            config = config,
            effectiveHostCap = allow.effectiveHostCap,
            nowMs = nowMs,
        )
    if (capacity.blocked != null) {
        val deferMs = capacity.previewRequestWindowDeferUntilMs
        return if (deferMs != null) WaitAdmission.Defer(deferMs) else WaitAdmission.Skip
    }
    val deferMs = capacity.previewRequestWindowDeferUntilMs
    if (deferMs != null) return WaitAdmission.Defer(deferMs)
    return WaitAdmission.Grantable(
        controlPool = false,
        priority = demand.priority,
    )
}

@Suppress("ReturnCount")
internal fun DefaultNetworkGateway.previewHardPreconditionRefusalLocked(
    egress: NetworkEgress,
    context: NetworkAttemptContext,
    config: NetworkGatewayConfig,
): NetworkGateway.Admission? {
    if (egress.host == DefaultNetworkGateway.GITHUB_API_HOST &&
        egress.credentialGroup.endsWith(DefaultNetworkGateway.ANON_SUFFIX) &&
        egress.source != NetworkSource.UpdateCheck
    ) {
        return NetworkGateway.Admission.FailFast(FailureCode.AuthRequired, reason = "anonDirectRestricted")
    }
    if (connectivity.offlineSuspended &&
        !connectivity.canIceBreak(context, DefaultNetworkGateway.OFFLINE_ICE_BREAK_KEY)
    ) {
        return NetworkGateway.Admission.FailFast(FailureCode.NetworkUnreachable, reason = "offlineSuspended")
    }
    if (channelGate.totalActiveZombies() >= config.globalMaxConcurrent) {
        return NetworkGateway.Admission.FailFast(FailureCode.ResourceStuck, reason = "poolSaturatedByZombies")
    }
    return null
}

internal fun DefaultNetworkGateway.previewCooldownDecisionLocked(
    egress: NetworkEgress,
    context: NetworkAttemptContext,
    nowMs: Long,
    canBreakSoftCooldown: Boolean,
): NetworkGateway.Admission? {
    val cooldown = cooldownAndFreeze.previewEffectiveCooldown(egress, nowMs) ?: return null
    return when {
        canBreakSoftCooldown && !cooldown.isAccountScoped -> {
            null
        }

        context.hasNextHop -> {
            NetworkGateway.Admission.SwitchHop(
                FailureCode.CooldownActive,
                cooldown.remainingMs,
                reason = "cooldown",
            )
        }

        cooldown.remainingMs <= DefaultNetworkGateway.SHORT_COOLDOWN_DEFER_THRESHOLD_MS -> {
            NetworkGateway.Admission.DeferUntil(cooldown.untilMonotonicMs, reason = "shortCooldown")
        }

        else -> {
            NetworkGateway.Admission.FailFast(
                FailureCode.CooldownActive,
                cooldown.remainingMs,
                reason = "longCooldown",
            )
        }
    }
}
