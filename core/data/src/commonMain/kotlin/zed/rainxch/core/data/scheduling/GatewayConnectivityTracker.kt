package zed.rainxch.core.data.scheduling

import kotlin.concurrent.Volatile

// Tracks short-window connectivity failures to trigger a single-flight ConnectivityJudge
// and exercise offline exoneration without touching hosts that received HTTP 429.
@Suppress("TooManyFunctions")
internal class GatewayConnectivityTracker {
    private val failures = ArrayDeque<FailureRecord>()
    private val rateLimitedHosts = mutableSetOf<String>()
    private val parentIceBreakKeys = LinkedHashMap<String, MutableSet<String>>()
    private var probeInFlightToken: Long? = null
    private var nextProbeToken = 1L
    private var probeEpoch = 0L
    private var lastProbeAtMs: Long? = null

    @Volatile
    var offlineSuspended: Boolean = false

    @Volatile
    var pendingOfflineIceBreakConfirmation: Boolean = false

    data class ProbeClaim(
        val hostsInWindow: Set<String>,
        val token: Long,
        val epoch: Long,
    )

    data class ProbeStamp(
        val epoch: Long,
        val token: Long?,
    )

    fun currentEpoch(): Long = probeEpoch

    fun canIceBreak(
        context: NetworkAttemptContext,
        key: String,
    ): Boolean =
        when {
            !context.effectiveUserInitiated() -> false
            else -> key !in (parentIceBreakKeys[scopeKey(context)] ?: emptySet())
        }

    fun markIceBreakUsed(
        context: NetworkAttemptContext,
        key: String,
    ) {
        if (!context.effectiveUserInitiated()) return
        parentIceBreakKeys.getOrPut(scopeKey(context)) { mutableSetOf() }.add(key)
        while (parentIceBreakKeys.size > MAX_TRACKED_PARENTS) {
            val oldest = parentIceBreakKeys.keys.firstOrNull() ?: break
            parentIceBreakKeys.remove(oldest)
        }
    }

    fun markRateLimitedHost(host: String) {
        rateLimitedHosts.add(host)
    }

    fun clearIceBreakScope(scopeKey: String) {
        parentIceBreakKeys.remove(scopeKey)
    }

    fun consumeOfflineIceBreak(
        context: NetworkAttemptContext,
        key: String,
    ) {
        offlineSuspended = false
        pendingOfflineIceBreakConfirmation = true
        lastProbeAtMs = null
        markIceBreakUsed(context, key)
    }

    fun recordConnectivityFailure(
        host: String,
        nowMs: Long,
    ): ProbeClaim? {
        val pendingConfirmation = pendingOfflineIceBreakConfirmation
        if (pendingConfirmation) pendingOfflineIceBreakConfirmation = false
        failures.addLast(FailureRecord(host, nowMs))
        while (failures.isNotEmpty() && nowMs - failures.first().atMs > DefaultNetworkGateway.CONNECTIVITY_FAILURE_WINDOW_MS) {
            failures.removeFirst()
        }
        val cooldownDone =
            lastProbeAtMs == null ||
                nowMs - lastProbeAtMs!! >= DefaultNetworkGateway.CONNECTIVITY_PROBE_COOLDOWN_MS
        val shouldProbe =
            (pendingConfirmation || failures.size >= DefaultNetworkGateway.CONNECTIVITY_TRIGGER_COUNT) &&
                probeInFlightToken == null &&
                (pendingConfirmation || cooldownDone)
        if (!shouldProbe) return null
        val token = nextProbeToken++
        probeInFlightToken = token
        return ProbeClaim(hostsInWindow = failures.map { it.host }.toSet(), token = token, epoch = probeEpoch)
    }

    fun abortProbe(claim: ProbeClaim) {
        if (claim.epoch == probeEpoch && probeInFlightToken == claim.token) {
            probeInFlightToken = null
        }
    }

    // Returns false when the generation/epoch moved on or the claim was already superseded; stale
    // verdicts must never touch the new network's offlineSuspended or channel state.
    fun applyVerdict(
        verdict: ConnectivityJudge.Verdict,
        hostsInWindow: Set<String>,
        nowMs: Long,
        channelGate: ChannelGate,
        stamp: ProbeStamp,
    ): Boolean {
        if (stamp.epoch != probeEpoch || (stamp.token != null && probeInFlightToken != stamp.token)) return false
        if (stamp.token != null) probeInFlightToken = null
        lastProbeAtMs = nowMs
        pendingOfflineIceBreakConfirmation = false
        if (verdict == ConnectivityJudge.Verdict.Offline) {
            channelGate.exonerateHosts(hostsInWindow - rateLimitedHosts)
            offlineSuspended = true
        } else {
            offlineSuspended = false
        }
        failures.clear()
        rateLimitedHosts.clear()
        return true
    }

    fun lastJudgementAtMs(): Long? = lastProbeAtMs

    fun onNetworkGenerationChanged() {
        probeEpoch += 1
        probeInFlightToken = null
        lastProbeAtMs = null
        offlineSuspended = false
        pendingOfflineIceBreakConfirmation = false
        failures.clear()
        rateLimitedHosts.clear()
        parentIceBreakKeys.clear()
    }

    fun resetSoftState() {
        probeEpoch += 1
        probeInFlightToken = null
        lastProbeAtMs = null
        offlineSuspended = false
        pendingOfflineIceBreakConfirmation = false
        failures.clear()
        rateLimitedHosts.clear()
        parentIceBreakKeys.clear()
    }

    private data class FailureRecord(
        val host: String,
        val atMs: Long,
    )

    private fun scopeKey(context: NetworkAttemptContext): String = context.parentOperationId ?: context.operationId

    private companion object {
        const val MAX_TRACKED_PARENTS = 64
    }
}
