package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import kotlin.concurrent.Volatile

// Tracks short-window connectivity failures, single-flight ConnectivityJudge probes, offline
// exoneration, and two-tier offline self-rejudge scheduling without touching gateway locks.
@Suppress("TooManyFunctions")
internal class GatewayConnectivityTracker {
    private val failures = ArrayDeque<FailureRecord>()
    private val rateLimitedHosts = mutableSetOf<String>()
    private val parentIceBreakKeys = LinkedHashMap<String, MutableSet<String>>()
    private var probeInFlightToken: Long? = null
    private var nextProbeToken = 1L
    private var probeEpoch = 0L
    private var lastProbeAtMs: Long? = null
    private var offlineRejudgeInFlight = false
    private var offlineRejudgeIntervalMs = DefaultNetworkGateway.OFFLINE_REJUDGE_FIRST_INTERVAL_MS
    private var nextOfflineRejudgeAtMs: Long? = null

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

    data class RejudgeStart(
        val claim: ProbeClaim?,
        val generation: Long,
        val epoch: Long,
        val isScheduledRejudge: Boolean,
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
        nextOfflineRejudgeAtMs = null
        offlineRejudgeIntervalMs = DefaultNetworkGateway.OFFLINE_REJUDGE_FIRST_INTERVAL_MS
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

    fun earliestOfflineRejudgeAtMs(
        nowMs: Long,
        hasDemand: Boolean,
    ): Long? {
        if (!offlineSuspended) nextOfflineRejudgeAtMs = null
        return if (!offlineSuspended || offlineRejudgeInFlight || !hasDemand) {
            null
        } else {
            nextOfflineRejudgeAtMs ?: ((lastProbeAtMs ?: nowMs) + offlineRejudgeIntervalMs).also {
                nextOfflineRejudgeAtMs = it
            }
        }
    }

    fun claimOfflineRejudgeOnDemand(
        nowMs: Long,
        generation: Long,
    ): RejudgeStart? {
        val lastMs = lastProbeAtMs
        val cooledDown = lastMs == null || nowMs - lastMs >= offlineRejudgeIntervalMs
        return if (!offlineSuspended || offlineRejudgeInFlight || !cooledDown) {
            null
        } else {
            offlineRejudgeInFlight = true
            nextOfflineRejudgeAtMs = null
            RejudgeStart(claim = null, generation = generation, epoch = probeEpoch, isScheduledRejudge = true)
        }
    }

    fun claimScheduledOfflineRejudge(
        nowMs: Long,
        generation: Long,
    ): RejudgeStart? {
        val scheduledAt = nextOfflineRejudgeAtMs
        val lastMs = lastProbeAtMs
        val ready = offlineSuspended && !offlineRejudgeInFlight && scheduledAt != null && nowMs >= scheduledAt
        return when {
            !ready -> {
                null
            }

            lastMs != null && nowMs - lastMs < offlineRejudgeIntervalMs -> {
                nextOfflineRejudgeAtMs = lastMs + offlineRejudgeIntervalMs
                null
            }

            else -> {
                offlineRejudgeInFlight = true
                nextOfflineRejudgeAtMs = null
                offlineRejudgeIntervalMs = DefaultNetworkGateway.OFFLINE_REJUDGE_RETRY_INTERVAL_MS
                RejudgeStart(claim = null, generation = generation, epoch = probeEpoch, isScheduledRejudge = true)
            }
        }
    }

    fun finishOfflineRejudge() {
        offlineRejudgeInFlight = false
        if (!offlineSuspended) {
            offlineRejudgeIntervalMs = DefaultNetworkGateway.OFFLINE_REJUDGE_FIRST_INTERVAL_MS
            nextOfflineRejudgeAtMs = null
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun launchJudgement(
        scope: CoroutineScope,
        judge: ConnectivityJudge,
        onSettled: suspend (ConnectivityJudge.Verdict) -> Unit,
    ) {
        scope.launch {
            val verdict = judgeWithTimeout(judge)
            onSettled(verdict)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun runJudgementSafely(
        judge: ConnectivityJudge,
        onSettled: suspend (ConnectivityJudge.Verdict) -> Unit,
        onAborted: suspend () -> Unit,
    ) {
        var settled = false
        try {
            onSettled(judgeWithTimeout(judge))
            settled = true
        } finally {
            if (!settled) onAborted()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun judgeWithTimeout(judge: ConnectivityJudge): ConnectivityJudge.Verdict =
        try {
            withTimeoutOrNull(DefaultNetworkGateway.CONNECTIVITY_PROBE_TIMEOUT_MS) { judge.judge() }
                ?: ConnectivityJudge.Verdict.Online
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ConnectivityJudge.Verdict.Online
        }

    @Suppress("LongParameterList")
    fun settleVerdict(
        start: RejudgeStart,
        verdict: ConnectivityJudge.Verdict,
        currentGen: Long,
        nowMs: Long,
        channelGate: ChannelGate,
        reporter: DiagnosticReporter,
    ): Boolean {
        val hostsInWindow = start.claim?.hostsInWindow ?: emptySet()
        val applied =
            if (currentGen == start.generation) {
                val wasOffline = offlineSuspended
                applyVerdict(
                    verdict,
                    hostsInWindow,
                    nowMs,
                    channelGate,
                    ProbeStamp(start.epoch, start.claim?.token),
                ).also { ok ->
                    if (ok && (verdict == ConnectivityJudge.Verdict.Offline || wasOffline != offlineSuspended)) {
                        NetworkGatewayDiagnostics.reportConnectivityVerdict(reporter, verdict, hostsInWindow.size, currentGen)
                    }
                }
            } else {
                start.claim?.let(::abortProbe)
                false
            }
        if (start.isScheduledRejudge) finishOfflineRejudge()
        return applied
    }

    fun abortStart(start: RejudgeStart) {
        start.claim?.let(::abortProbe)
        if (start.isScheduledRejudge) finishOfflineRejudge()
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
            offlineRejudgeIntervalMs = DefaultNetworkGateway.OFFLINE_REJUDGE_FIRST_INTERVAL_MS
            nextOfflineRejudgeAtMs = null
        }
        failures.clear()
        rateLimitedHosts.clear()
        return true
    }

    fun onNetworkGenerationChanged() {
        resetInternal()
    }

    fun resetSoftState() {
        resetInternal()
    }

    private fun resetInternal() {
        probeEpoch += 1
        probeInFlightToken = null
        lastProbeAtMs = null
        offlineSuspended = false
        pendingOfflineIceBreakConfirmation = false
        offlineRejudgeInFlight = false
        offlineRejudgeIntervalMs = DefaultNetworkGateway.OFFLINE_REJUDGE_FIRST_INTERVAL_MS
        nextOfflineRejudgeAtMs = null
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
