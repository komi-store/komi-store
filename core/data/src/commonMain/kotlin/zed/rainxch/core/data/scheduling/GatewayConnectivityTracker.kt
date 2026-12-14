package zed.rainxch.core.data.scheduling

// Tracks short-window connectivity failures to trigger a single-flight ConnectivityJudge
// and exercise offline exoneration without touching hosts that received HTTP 429.
internal class GatewayConnectivityTracker {
    private val failures = ArrayDeque<FailureRecord>()
    private val rateLimitedHosts = mutableSetOf<String>()
    private val parentIceBreakKeys = LinkedHashMap<String, MutableSet<String>>()
    private var probeInFlight = false
    private var lastProbeAtMs: Long? = null
    var offlineSuspended: Boolean = false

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

    fun recordConnectivityFailure(
        host: String,
        nowMs: Long,
    ): Set<String>? {
        failures.addLast(FailureRecord(host, nowMs))
        while (failures.isNotEmpty() && nowMs - failures.first().atMs > DefaultNetworkGateway.CONNECTIVITY_FAILURE_WINDOW_MS) {
            failures.removeFirst()
        }
        val cooldownDone =
            lastProbeAtMs == null ||
                nowMs - lastProbeAtMs!! >= DefaultNetworkGateway.CONNECTIVITY_PROBE_COOLDOWN_MS
        val shouldProbe = failures.size >= DefaultNetworkGateway.CONNECTIVITY_TRIGGER_COUNT && !probeInFlight && cooldownDone
        if (!shouldProbe) return null
        probeInFlight = true
        return failures.map { it.host }.toSet()
    }

    fun applyVerdict(
        verdict: ConnectivityJudge.Verdict,
        hostsInWindow: Set<String>,
        nowMs: Long,
        channelGate: ChannelGate,
    ) {
        probeInFlight = false
        lastProbeAtMs = nowMs
        if (verdict == ConnectivityJudge.Verdict.Offline) {
            channelGate.exonerateHosts(hostsInWindow - rateLimitedHosts)
            offlineSuspended = true
        } else {
            offlineSuspended = false
        }
        failures.clear()
        rateLimitedHosts.clear()
    }

    fun lastJudgementAtMs(): Long? = lastProbeAtMs

    fun onNetworkGenerationChanged() {
        offlineSuspended = false
        failures.clear()
        parentIceBreakKeys.clear()
    }

    fun resetSoftState() {
        offlineSuspended = false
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
