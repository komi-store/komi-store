package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskDemand
import kotlin.concurrent.Volatile

// Pure in-memory 3-state per-host health gate. Always cold-starts in Cautious(target=1) on a new
// process instance; SoftGlitch never increments hardFailures, TargetTerminal has zero penalty.
@Suppress("TooManyFunctions")
internal class ChannelGate {
    enum class HealthState(
        val wireName: String,
    ) {
        Normal("normal"),
        Cautious("cautious"),
        Suspended("suspended"),
    }

    enum class SuspendReason {
        Connectivity,
        ServerError,
    }

    data class Snapshot(
        val host: String,
        val state: HealthState,
        val hardFailures: Int,
        val cleanSuccesses: Int,
        val probeFailures: Int,
        val activeZombies: Int,
        val pendingProbeConfirmation: Boolean,
        val suspendedUntilMs: Long?,
        val lastTriedAtMs: Long?,
    )

    data class AdmitRequest(
        val host: String,
        val baseCap: Int,
        val nowMs: Long,
        val userInitiated: Boolean,
        val demand: TaskDemand,
        val source: NetworkSource,
        val isDownload: Boolean = false,
    )

    sealed interface AdmitCheck {
        data class Allow(
            val effectiveHostCap: Int,
            val state: HealthState,
            val brokeIce: Boolean = false,
        ) : AdmitCheck

        data object SaturatedByZombies : AdmitCheck

        data object Suspended : AdmitCheck

        data object PrefetchBlocked : AdmitCheck
    }

    fun interface Prober {
        suspend fun probe(host: String): Boolean
    }

    data class ReadOnlyHealth(
        val state: HealthState,
        val activeZombies: Int,
    )

    private data class CapSnapshot(
        val state: HealthState,
        val activeZombies: Int,
        val suspendedAtMs: Long?,
    )

    data class PendingProbe(
        val host: String,
        val generation: Long,
        val attemptId: Long,
    )

    private val entries = mutableMapOf<String, Entry>()
    private var probeInFlight = false
    private var probeAttemptId = 0L
    private var nextProbeAttemptId = 1L

    @Volatile
    private var capSnapshots: Map<String, CapSnapshot> = emptyMap()

    fun isProbeInFlight(): Boolean = probeInFlight

    fun claimProbe(
        host: String,
        generation: Long,
    ): PendingProbe {
        probeInFlight = true
        val attemptId = nextProbeAttemptId++
        probeAttemptId = attemptId
        return PendingProbe(host = host, generation = generation, attemptId = attemptId)
    }

    fun tryCompleteProbe(probe: PendingProbe): Boolean {
        if (!probeInFlight || probeAttemptId != probe.attemptId) return false
        probeInFlight = false
        return true
    }

    @Suppress("LongParameterList")
    fun settleProbeResult(
        probe: PendingProbe,
        succeeded: Boolean,
        currentGen: Long,
        nowMs: Long,
        reporter: DiagnosticReporter,
    ): Boolean {
        if (!tryCompleteProbe(probe) || currentGen != probe.generation) return false
        val wasSuspended = readOnlyHealth(probe.host, nowMs).state == HealthState.Suspended
        onProbeResult(probe.host, succeeded, nowMs)
        NetworkGatewayDiagnostics.reportChannelProbeSettled(reporter, probe.host, succeeded, currentGen)
        if (!wasSuspended && readOnlyHealth(probe.host, nowMs).state == HealthState.Suspended) {
            NetworkGatewayDiagnostics.reportChannelBanTripped(reporter, probe.host, currentGen)
        }
        return true
    }

    fun clearInFlightProbe() {
        probeInFlight = false
    }

    fun claimDueSelfWakeProbe(
        host: String,
        nowMs: Long,
        generation: Long,
        isCooldownBlocked: Boolean,
    ): PendingProbe? {
        if (probeInFlight || isCooldownBlocked) return null
        val snap = snapshot(host, nowMs)
        val until = snap.suspendedUntilMs
        return if (until != null && snap.state == HealthState.Suspended && nowMs >= until) {
            claimProbe(host, generation)
        } else {
            null
        }
    }

    fun claimNextBanPoolProbe(
        excludingHost: String?,
        nowMs: Long,
        generation: Long,
        isCooldownBlocked: (String) -> Boolean,
        hostCapOf: (String) -> Int,
    ): PendingProbe? =
        if (probeInFlight) {
            null
        } else {
            nextBanPoolCandidate(excludingHost, nowMs, isCooldownBlocked, hostCapOf)?.let { host ->
                claimProbe(host, generation)
            }
        }

    fun mapRefusal(
        check: AdmitCheck,
        hasNextHop: Boolean,
    ): NetworkGateway.Admission =
        when (check) {
            AdmitCheck.SaturatedByZombies -> {
                if (hasNextHop) {
                    NetworkGateway.Admission.SwitchHop(FailureCode.ResourceStuck, reason = "hostSaturatedByZombies")
                } else {
                    NetworkGateway.Admission.FailFast(FailureCode.ResourceStuck, reason = "hostSaturatedByZombies")
                }
            }

            AdmitCheck.Suspended -> {
                if (hasNextHop) {
                    NetworkGateway.Admission.SwitchHop(FailureCode.NetworkUnreachable, reason = "channelSuspended")
                } else {
                    NetworkGateway.Admission.FailFast(FailureCode.NetworkUnreachable, reason = "channelSuspended")
                }
            }

            AdmitCheck.PrefetchBlocked -> {
                NetworkGateway.Admission.FailFast(FailureCode.NetworkUnreachable, reason = "prefetchBlockedInDegradedChannel")
            }

            is AdmitCheck.Allow -> {
                error("unexpected allow in refusal mapper")
            }
        }

    // Pure side-effect-free read against immutable snapshot for lock-free source cap queries.
    fun readOnlyHealth(
        host: String,
        nowMs: Long,
    ): ReadOnlyHealth {
        val snap = capSnapshots[host] ?: return ReadOnlyHealth(HealthState.Cautious, 0)
        val effectiveState =
            if (snap.state == HealthState.Suspended &&
                snap.suspendedAtMs != null &&
                nowMs - snap.suspendedAtMs >= MAX_BAN_EXPIRY_MS
            ) {
                HealthState.Cautious
            } else {
                snap.state
            }
        return ReadOnlyHealth(effectiveState, snap.activeZombies)
    }

    fun hasEntry(host: String): Boolean = entries.containsKey(host)

    fun expireBansIfDue(nowMs: Long): Boolean {
        var expiredAny = false
        for (entry in entries.values) {
            if (expireBanIfDue(entry, nowMs)) expiredAny = true
        }
        if (expiredAny) publishCapSnapshots()
        return expiredAny
    }

    fun snapshot(
        host: String,
        nowMs: Long,
    ): Snapshot {
        val entry = entries[host] ?: return coldSnapshot(host)
        if (expireBanIfDue(entry, nowMs)) {
            publishCapSnapshots()
        }
        return entry.toSnapshot(host)
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    fun evaluate(request: AdmitRequest): AdmitCheck {
        val entry = entries[request.host]
        if ((entry?.activeZombies ?: 0) >= request.baseCap) {
            return AdmitCheck.SaturatedByZombies
        }

        val effectiveState =
            when {
                entry == null -> HealthState.Cautious

                entry.state == HealthState.Suspended &&
                    entry.suspendedAtMs != null &&
                    request.nowMs - entry.suspendedAtMs!! >= MAX_BAN_EXPIRY_MS -> HealthState.Cautious

                else -> entry.state
            }
        val isSourcePrefetch = request.source == NetworkSource.Prefetch
        if (effectiveState == HealthState.Suspended) {
            if (isSourcePrefetch || request.demand == TaskDemand.SpareCapacityOnly) return AdmitCheck.PrefetchBlocked
            if (!request.userInitiated) return AdmitCheck.Suspended
            return AdmitCheck.Allow(
                effectiveHostCap = minOf(request.baseCap, CAUTIOUS_MAX_CONCURRENT),
                state = HealthState.Cautious,
                brokeIce = true,
            )
        }
        if (isSourcePrefetch && effectiveState == HealthState.Cautious) {
            return AdmitCheck.PrefetchBlocked
        }
        // A download holds its slot for minutes, so a host that is only not proven yet must not make the next ones wait.
        val cap =
            if (effectiveState == HealthState.Cautious && !request.isDownload) {
                minOf(request.baseCap, CAUTIOUS_MAX_CONCURRENT)
            } else {
                request.baseCap
            }
        return AdmitCheck.Allow(effectiveHostCap = cap, state = effectiveState)
    }

    fun touchEntry(
        host: String,
        nowMs: Long,
    ) {
        val created = !entries.containsKey(host)
        val entry = entries.getOrPut(host) { Entry() }
        val expired = expireBanIfDue(entry, nowMs)
        if (created || expired) publishCapSnapshots()
    }

    fun applyIceBreak(
        host: String,
        nowMs: Long,
    ) {
        val entry = entries.getOrPut(host) { Entry() }
        entry.state = HealthState.Cautious
        entry.pendingProbeConfirmation = true
        entry.cleanSuccesses = 0
        entry.hardFailures = 0
        entry.lastTriedAtMs = nowMs
        entry.suspendedUntilMs = null
        entry.suspendedAtMs = null
        publishCapSnapshots()
    }

    @Suppress("ReturnCount")
    fun checkAdmit(request: AdmitRequest): AdmitCheck {
        touchEntry(request.host, request.nowMs)
        val check = evaluate(request)
        if (check is AdmitCheck.Allow && check.brokeIce) {
            applyIceBreak(request.host, request.nowMs)
        }
        return check
    }

    data class SignalEffects(
        val checkConnectivityFailure: Boolean = false,
        val claimPiggyback: Boolean = false,
        val emitAvailability: Boolean = false,
        val clearAnonRestricted: Boolean = false,
    )

    @Suppress("LongParameterList")
    fun applyBusinessSignal(
        egress: NetworkEgress,
        signal: AdapterSignal,
        context: NetworkAttemptContext?,
        nowMs: Long,
        networkGen: Long,
        connectivity: GatewayConnectivityTracker,
        cooldownAndFreeze: GatewayCooldownAndFreezeTracker,
        reporter: DiagnosticReporter,
    ): SignalEffects {
        val wasSuspended = readOnlyHealth(egress.host, nowMs).state == HealthState.Suspended
        val effects =
            when (signal) {
                AdapterSignal.Ok -> {
                    connectivity.pendingOfflineIceBreakConfirmation = false
                    onOk(egress.host)
                    SignalEffects(
                        claimPiggyback = true,
                        emitAvailability = true,
                        clearAnonRestricted =
                            egress.host == DefaultNetworkGateway.GITHUB_API_HOST &&
                                !egress.credentialGroup.endsWith(DefaultNetworkGateway.ANON_SUFFIX),
                    )
                }

                is AdapterSignal.SoftGlitch -> {
                    onSoftGlitch(egress.host)
                    SignalEffects(claimPiggyback = true)
                }

                is AdapterSignal.HardFail -> {
                    onHardFail(egress.host, nowMs, signal.isConnectivityError)
                    SignalEffects(checkConnectivityFailure = signal.isConnectivityError, claimPiggyback = true)
                }

                is AdapterSignal.RateLimited -> {
                    cooldownAndFreeze.recordAdapterRateLimit(
                        egress = egress,
                        signal = signal,
                        context = context,
                        nowMs = nowMs,
                        connectivity = connectivity,
                        channelGate = this,
                        affectsSharedHost = egress.trafficClass != NetworkTrafficClass.AuthControl,
                    )
                    SignalEffects()
                }

                is AdapterSignal.TargetTerminal -> {
                    onTargetTerminal(egress.host)
                    SignalEffects()
                }

                is AdapterSignal.ZombieChanged -> {
                    onZombieChanged(egress.host, signal.delta, signal.crashed, nowMs)
                    SignalEffects(emitAvailability = true)
                }
            }
        if (!wasSuspended && readOnlyHealth(egress.host, nowMs).state == HealthState.Suspended) {
            NetworkGatewayDiagnostics.reportChannelBanTripped(reporter, egress.host, networkGen)
        }
        return effects
    }

    fun onOk(host: String) {
        val entry = entries.getOrPut(host) { Entry() }
        entry.hardFailures = 0
        entry.cleanSuccesses += 1
        if (entry.state == HealthState.Cautious &&
            entry.activeZombies == 0 &&
            entry.cleanSuccesses >= CLEAN_SUCCESSES_FOR_NORMAL
        ) {
            entry.state = HealthState.Normal
            entry.probeFailures = 0
            entry.pendingProbeConfirmation = false
            entry.suspendedReason = null
            entry.suspendedUntilMs = null
            entry.suspendedAtMs = null
        }
        publishCapSnapshots()
    }

    fun onSoftGlitch(host: String) {
        val entry = entries.getOrPut(host) { Entry() }
        if (entry.state == HealthState.Normal) {
            entry.state = HealthState.Cautious
        }
        entry.cleanSuccesses = 0
        publishCapSnapshots()
    }

    fun onHardFail(
        host: String,
        nowMs: Long,
        isConnectivityError: Boolean,
    ) {
        val entry = entries.getOrPut(host) { Entry() }
        entry.cleanSuccesses = 0
        val reason = if (isConnectivityError) SuspendReason.Connectivity else SuspendReason.ServerError

        if (entry.pendingProbeConfirmation) {
            entry.probeFailures += 1
            tripToBanPool(entry, nowMs, reason)
            publishCapSnapshots()
            return
        }

        entry.hardFailures += 1
        if (entry.hardFailures >= HARD_FAIL_TRIP_THRESHOLD) {
            tripToBanPool(entry, nowMs, reason)
        } else if (entry.state == HealthState.Normal) {
            entry.state = HealthState.Cautious
        }
        publishCapSnapshots()
    }

    fun onTargetTerminal(host: String) {
        val _ = entries[host]
    }

    fun onRateLimited(host: String) {
        val entry = entries.getOrPut(host) { Entry() }
        if (entry.state == HealthState.Normal) {
            entry.state = HealthState.Cautious
        }
        entry.cleanSuccesses = 0
        entry.hardFailures = 0
        publishCapSnapshots()
    }

    fun onZombieChanged(
        host: String,
        delta: Int,
        crashed: Boolean,
        nowMs: Long,
    ) {
        val entry = entries.getOrPut(host) { Entry() }
        entry.activeZombies = (entry.activeZombies + delta).coerceAtLeast(0)
        if (entry.activeZombies > 0 && entry.state == HealthState.Normal) {
            entry.state = HealthState.Cautious
            entry.cleanSuccesses = 0
        }
        if (delta < 0 && crashed) {
            onHardFail(host, nowMs, isConnectivityError = false)
        } else {
            publishCapSnapshots()
        }
    }

    fun nextBanPoolCandidate(
        excludingHost: String?,
        nowMs: Long,
        isCooldownBlocked: (String) -> Boolean,
        hostCapOf: (String) -> Int,
    ): String? {
        var expiredAny = false
        for (entry in entries.values) {
            if (expireBanIfDue(entry, nowMs)) expiredAny = true
        }
        if (expiredAny) publishCapSnapshots()
        return entries.entries
            .asSequence()
            .filter { (host, entry) ->
                entry.state == HealthState.Suspended &&
                    host != excludingHost &&
                    entry.activeZombies < hostCapOf(host) &&
                    !isCooldownBlocked(host) &&
                    (entry.suspendedUntilMs == null || nowMs >= entry.suspendedUntilMs!!)
            }.sortedWith(
                compareBy<Map.Entry<String, Entry>>(
                    { it.value.probeFailures },
                    { it.value.lastTriedAtMs ?: Long.MIN_VALUE },
                    { it.key },
                ),
            ).firstOrNull()
            ?.key
    }

    fun onProbeResult(
        host: String,
        succeeded: Boolean,
        nowMs: Long,
    ) {
        val entry = entries[host] ?: return
        if (succeeded) {
            entry.state = HealthState.Cautious
            entry.pendingProbeConfirmation = true
            entry.cleanSuccesses = 0
            entry.hardFailures = 0
            entry.lastTriedAtMs = nowMs
            entry.suspendedUntilMs = null
            entry.suspendedAtMs = null
        } else {
            entry.probeFailures += 1
            tripToBanPool(entry, nowMs, entry.suspendedReason ?: SuspendReason.Connectivity)
        }
        publishCapSnapshots()
    }

    fun onNetworkGenerationChanged() {
        probeInFlight = false
        for (entry in entries.values) {
            resetEntryToCautious(entry, clearProbeFailures = false)
        }
        publishCapSnapshots()
    }

    fun exonerateHosts(hosts: Set<String>) {
        for (host in hosts) {
            entries[host]?.let { resetEntryToCautious(it, clearProbeFailures = true) }
        }
        publishCapSnapshots()
    }

    fun resetSoftState() {
        probeInFlight = false
        for (entry in entries.values) {
            resetEntryToCautious(entry, clearProbeFailures = true)
        }
        publishCapSnapshots()
    }

    fun activeZombiesFor(host: String): Int = entries[host]?.activeZombies ?: 0

    fun totalActiveZombies(): Int = entries.values.sumOf { it.activeZombies }

    fun trippedChannelCount(nowMs: Long): Int {
        var expiredAny = false
        for (entry in entries.values) {
            if (expireBanIfDue(entry, nowMs)) expiredAny = true
        }
        if (expiredAny) publishCapSnapshots()
        return entries.values.count { it.state == HealthState.Suspended }
    }

    // Earliest executable moment any suspended channel can either self-probe (after both its
    // ban tier and any host rate-limit cooldown clear) or hit the 20-minute hard expiry. Returns
    // null while an async channel probe is already in flight so the timer never spins.
    @Suppress("UnusedParameter")
    fun earliestAttentionAtMs(
        nowMs: Long,
        probeInFlight: Boolean = false,
        hostCooldownUntilMs: (String) -> Long = { 0L },
    ): Long? {
        if (probeInFlight) return null
        return entries.entries
            .asSequence()
            .filter { (_, entry) -> entry.state == HealthState.Suspended }
            .mapNotNull { (host, entry) ->
                val firstBannedAtMs = entry.suspendedAtMs ?: return@mapNotNull null
                val hardExpiryMs = firstBannedAtMs + MAX_BAN_EXPIRY_MS
                val cooldownUntilMs = entry.suspendedUntilMs ?: Long.MAX_VALUE
                val executableAtMs = maxOf(cooldownUntilMs, hostCooldownUntilMs(host))
                minOf(hardExpiryMs, executableAtMs)
            }.minOrNull()
    }

    @Suppress("TooGenericExceptionCaught")
    fun launchSingleFlightProbe(
        scope: CoroutineScope,
        host: String,
        prober: Prober,
        onSettled: suspend (Boolean) -> Unit,
    ) {
        scope.launch {
            val succeeded =
                try {
                    withTimeoutOrNull(PROBE_TIMEOUT_MS) { prober.probe(host) } == true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
            onSettled(succeeded)
        }
    }

    fun hasResettableSoftState(nowMs: Long): Boolean {
        var expiredAny = false
        for (entry in entries.values) {
            if (expireBanIfDue(entry, nowMs)) expiredAny = true
        }
        if (expiredAny) publishCapSnapshots()
        return entries.values.any { entry ->
            entry.state == HealthState.Suspended || entry.hardFailures > 0 || entry.probeFailures > 0
        }
    }

    private fun resetEntryToCautious(
        entry: Entry,
        clearProbeFailures: Boolean,
    ) {
        entry.state = HealthState.Cautious
        entry.hardFailures = 0
        if (clearProbeFailures) entry.probeFailures = 0
        entry.cleanSuccesses = 0
        entry.pendingProbeConfirmation = false
        entry.suspendedUntilMs = null
        entry.suspendedAtMs = null
        entry.suspendedReason = null
    }

    private fun tripToBanPool(
        entry: Entry,
        nowMs: Long,
        reason: SuspendReason,
    ) {
        entry.state = HealthState.Suspended
        entry.hardFailures = 0
        entry.cleanSuccesses = 0
        entry.pendingProbeConfirmation = false
        entry.lastTriedAtMs = nowMs
        // Anchor the 20m expiry to the first trip; later probe failures or 5xx storms must not refresh it.
        entry.suspendedAtMs = entry.suspendedAtMs ?: nowMs
        entry.suspendedUntilMs = nowMs + banCooldownMs(entry.probeFailures)
        entry.suspendedReason = reason
    }

    private fun expireBanIfDue(
        entry: Entry,
        nowMs: Long,
    ): Boolean {
        val suspendedAt = entry.suspendedAtMs
        val expired =
            suspendedAt != null &&
                entry.state == HealthState.Suspended &&
                nowMs - suspendedAt >= MAX_BAN_EXPIRY_MS
        if (expired) {
            resetEntryToCautious(entry, clearProbeFailures = false)
        }
        return expired
    }

    private fun publishCapSnapshots() {
        capSnapshots =
            entries.mapValues { (_, entry) ->
                CapSnapshot(
                    state = entry.state,
                    activeZombies = entry.activeZombies,
                    suspendedAtMs = entry.suspendedAtMs,
                )
            }
    }

    private fun coldSnapshot(host: String): Snapshot =
        Snapshot(
            host = host,
            state = HealthState.Cautious,
            hardFailures = 0,
            cleanSuccesses = 0,
            probeFailures = 0,
            activeZombies = 0,
            pendingProbeConfirmation = false,
            suspendedUntilMs = null,
            lastTriedAtMs = null,
        )

    private class Entry {
        var state: HealthState = HealthState.Cautious
        var hardFailures: Int = 0
        var cleanSuccesses: Int = 0
        var probeFailures: Int = 0
        var activeZombies: Int = 0
        var pendingProbeConfirmation: Boolean = false
        var suspendedUntilMs: Long? = null
        var suspendedAtMs: Long? = null
        var lastTriedAtMs: Long? = null
        var suspendedReason: SuspendReason? = null

        fun toSnapshot(host: String): Snapshot =
            Snapshot(
                host = host,
                state = state,
                hardFailures = hardFailures,
                cleanSuccesses = cleanSuccesses,
                probeFailures = probeFailures,
                activeZombies = activeZombies,
                pendingProbeConfirmation = pendingProbeConfirmation,
                suspendedUntilMs = suspendedUntilMs,
                lastTriedAtMs = lastTriedAtMs,
            )
    }

    companion object {
        const val CAUTIOUS_MAX_CONCURRENT = 1
        const val HARD_FAIL_TRIP_THRESHOLD = 3
        const val CLEAN_SUCCESSES_FOR_NORMAL = 2
        const val BAN_COOLDOWN_TIER_0_MS = 15_000L
        const val BAN_COOLDOWN_TIER_1_MS = 60_000L
        const val BAN_COOLDOWN_TIER_2_MS = 180_000L
        const val MAX_BAN_EXPIRY_MS = 20 * 60_000L
        const val PROBE_TIMEOUT_MS = 2_500L

        fun banCooldownMs(probeFailures: Int): Long =
            when {
                probeFailures <= 0 -> BAN_COOLDOWN_TIER_0_MS
                probeFailures == 1 -> BAN_COOLDOWN_TIER_1_MS
                else -> BAN_COOLDOWN_TIER_2_MS
            }
    }
}
