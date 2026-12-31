package zed.rainxch.core.data.scheduling

import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.scheduling.FailureCode
import kotlin.concurrent.Volatile

// Owns AuthFreezeLease records and adapter-reported host cooldowns for DefaultNetworkGateway.
@Suppress("TooManyFunctions")
internal class GatewayCooldownAndFreezeTracker(
    private val cooldownSource: EgressCooldownSource,
    private val monotonicClock: MonotonicClock,
    private val reporter: DiagnosticReporter,
) {
    private val adapterCooldowns = mutableMapOf<CooldownKey, AdapterCooldown>()
    private val headerlessGithubStrikes = mutableMapOf<CooldownKey, Int>()
    private val activeFreezes = mutableMapOf<Long, FreezeRecord>()

    @Volatile
    private var activeFreezesSnapshot: Map<Long, FreezeRecord> = emptyMap()

    private var nextFreezeId = 1L

    @Volatile
    private var adapterCooldownUntilByHost: Map<String, Long> = emptyMap()

    fun hasActiveFreeze(): Boolean = activeFreezesSnapshot.values.any { it.active }

    fun activeCooldownCount(nowMs: Long): Int =
        adapterCooldowns.values.count { nowMs < it.untilMonotonicMs } +
            cooldownSource.activeCooldownExpiriesMs(nowMs).size

    fun hasResettableCooldown(nowMs: Long): Boolean = adapterCooldowns.values.any { !it.isAccountScoped && nowMs < it.untilMonotonicMs }

    fun pruneExpiredAdapterCooldowns(nowMs: Long): Boolean {
        val removed = adapterCooldowns.entries.removeAll { nowMs >= it.value.untilMonotonicMs }
        if (removed) publishAdapterCooldownSnapshot()
        return removed
    }

    fun earliestDeadlineAtMs(nowMs: Long): Long? {
        val adapterEarliest =
            adapterCooldowns.values
                .asSequence()
                .map { it.untilMonotonicMs }
                .filter { nowMs < it }
                .minOrNull()
        val sourceEarliest =
            cooldownSource
                .activeCooldownExpiriesMs(nowMs)
                .asSequence()
                .filter { nowMs < it }
                .minOrNull()
        val freezeEarliest =
            activeFreezes.values
                .asSequence()
                .filter { it.active }
                .map { it.expiresAtMonotonicMs }
                .minOrNull()
        return listOfNotNull(adapterEarliest, sourceEarliest, freezeEarliest).minOrNull()
    }

    // Thread-safe host cooldown deadline aligned with isHostCooldownBlocked.
    fun hostCooldownUntilMs(
        host: String,
        nowMs: Long,
    ): Long {
        val adapterUntil = adapterCooldownUntilByHost[host]?.takeIf { nowMs < it } ?: 0L
        val sourceUntil = cooldownSource.hostCooldownUntilMs(host, nowMs).takeIf { nowMs < it } ?: 0L
        return maxOf(adapterUntil, sourceUntil)
    }

    fun isHostCooldownBlocked(
        host: String,
        nowMs: Long,
    ): Boolean = hostCooldownUntilMs(host, nowMs) > nowMs || cooldownSource.isHostCoolingDown(host, nowMs)

    fun clearNonAccountCooldowns() {
        adapterCooldowns.entries.removeAll { !it.value.isAccountScoped }
        headerlessGithubStrikes.clear()
        publishAdapterCooldownSnapshot()
    }

    fun clearHeaderlessStrikes(egress: NetworkEgress) {
        headerlessGithubStrikes.remove(cooldownKey(egress))
    }

    fun syncExpired(nowMs: Long): Pair<Boolean, Boolean> = expireTimedOutFreezes(nowMs) to pruneExpiredAdapterCooldowns(nowMs)

    @Suppress("LongParameterList")
    fun handleMediaSignal(
        egress: NetworkEgress,
        signal: AdapterSignal,
        context: NetworkAttemptContext?,
        nowMs: Long,
        connectivity: GatewayConnectivityTracker,
        channelGate: ChannelGate,
    ): Boolean =
        when (signal) {
            is AdapterSignal.RateLimited -> {
                recordAdapterRateLimit(egress, signal, context, nowMs, connectivity, channelGate, affectsSharedHost = false)
                true
            }

            is AdapterSignal.HardFail -> {
                NetworkGatewayDiagnostics.reportMediaHardFailIsolated(reporter, egress, signal, context)
                false
            }

            else -> {
                false
            }
        }

    fun isAuthFrozenFor(egress: NetworkEgress): Boolean =
        egress.host == GITHUB_API_HOST &&
            egress.trafficClass != NetworkTrafficClass.BulkTransfer &&
            egress.trafficClass != NetworkTrafficClass.AuthControl &&
            egress.trafficClass != NetworkTrafficClass.MediaProbe &&
            activeFreezesSnapshot.values.any { it.active && it.scope == AuthFreezeLease.Scope.GitHubApi }

    fun createFreeze(
        scope: AuthFreezeLease.Scope,
        nowMs: Long,
        timeoutMs: Long,
        activeControlCount: Int,
        config: NetworkGatewayConfig,
    ): FreezeRecord {
        val freezeId = nextFreezeId++
        val created = FreezeRecord(freezeId, scope, nowMs + timeoutMs)
        activeFreezes[freezeId] = created
        publishFreezeSnapshot()
        NetworkGatewayDiagnostics.reportAuthFreezeLifecycle(
            reporter,
            freezeId,
            acquired = true,
            activeControlCount,
            config,
        )
        return created
    }

    fun buildFreezeLease(
        record: FreezeRecord,
        onRelease: suspend (Long) -> Unit,
    ): AuthFreezeLease =
        object : AuthFreezeLease {
            override val scope: AuthFreezeLease.Scope = record.scope
            override val isActive: Boolean get() = record.active

            override suspend fun release() {
                onRelease(record.id)
            }
        }

    fun releaseFreeze(
        freezeId: Long,
        activeControlCount: Int,
        config: NetworkGatewayConfig,
    ): Boolean {
        val removed = activeFreezes.remove(freezeId) ?: return false
        removed.active = false
        publishFreezeSnapshot()
        NetworkGatewayDiagnostics.reportAuthFreezeLifecycle(
            reporter,
            removed.id,
            acquired = false,
            activeControlCount,
            config,
        )
        return true
    }

    fun expireTimedOutFreezes(nowMs: Long): Boolean {
        val expiredIds = activeFreezes.values.filter { nowMs >= it.expiresAtMonotonicMs }.map { it.id }
        if (expiredIds.isEmpty()) return false
        for (id in expiredIds) {
            val removed = activeFreezes.remove(id) ?: continue
            removed.active = false
            reportFreezeTimeout(removed)
        }
        publishFreezeSnapshot()
        return true
    }

    data class CooldownDecision(
        val refusal: NetworkGateway.Admission? = null,
        val bypassedSoftCooldown: Boolean = false,
    )

    fun evaluateCooldown(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        nowMs: Long,
        canBreakSoftCooldown: Boolean,
        shortDeferThresholdMs: Long = DefaultNetworkGateway.SHORT_COOLDOWN_DEFER_THRESHOLD_MS,
    ): CooldownDecision {
        val cooldown = effectiveCooldown(egress, nowMs) ?: return CooldownDecision()
        if (cooldown.newlyObservedClamp) {
            NetworkGatewayDiagnostics.reportFallback(
                reporter = reporter,
                fallbackKind = "RateLimitClamped",
                severity = DiagnosticSeverity.WARN,
                host = egress.host,
                detailCode = cooldown.clampReason,
                operationId = context.operationId,
                parentOperationId = context.parentOperationId,
                stage = "network-admission",
                extraData = mapOf("remainingMs" to cooldown.remainingMs.toString()),
            )
        }
        return when {
            canBreakSoftCooldown && !cooldown.isAccountScoped -> {
                CooldownDecision(bypassedSoftCooldown = true)
            }

            context.hasNextHop -> {
                CooldownDecision(
                    refusal = NetworkGateway.Admission.SwitchHop(FailureCode.CooldownActive, cooldown.remainingMs, reason = "cooldown"),
                )
            }

            cooldown.remainingMs <= shortDeferThresholdMs -> {
                CooldownDecision(
                    refusal = NetworkGateway.Admission.DeferUntil(cooldown.untilMonotonicMs, reason = "shortCooldown"),
                )
            }

            else -> {
                CooldownDecision(
                    refusal = NetworkGateway.Admission.FailFast(FailureCode.CooldownActive, cooldown.remainingMs, reason = "longCooldown"),
                )
            }
        }
    }

    fun effectiveCooldown(
        egress: NetworkEgress,
        nowMs: Long,
    ): ActiveCooldown? {
        val sourceCooldown = cooldownSource.activeCooldownFor(egress, nowMs)
        val adapterEntry = adapterCooldowns[cooldownKey(egress)]
        val adapterCooldown =
            adapterEntry?.takeIf { nowMs < it.untilMonotonicMs }?.let { entry ->
                ActiveCooldown(
                    untilMonotonicMs = entry.untilMonotonicMs,
                    remainingMs = entry.untilMonotonicMs - nowMs,
                    isAccountScoped = entry.isAccountScoped,
                    wasClamped = false,
                    clampReason = null,
                    newlyObservedClamp = false,
                )
            }
        return listOfNotNull(sourceCooldown, adapterCooldown).maxByOrNull { it.untilMonotonicMs }
    }

    @Suppress("LongParameterList")
    fun recordAdapterRateLimit(
        egress: NetworkEgress,
        signal: AdapterSignal.RateLimited,
        context: NetworkAttemptContext?,
        nowMs: Long,
        connectivity: GatewayConnectivityTracker,
        channelGate: ChannelGate,
        affectsSharedHost: Boolean = true,
    ) {
        val isGithub = egress.host == GITHUB_API_HOST
        val key = cooldownKey(egress)
        val strikes = nextHeaderlessGithubStrikes(key, isGithub, signal)
        val resolved = resolveRateLimitDuration(isGithub, signal, strikes)
        if (resolved.wasClamped) {
            reportClampedRateLimit(egress, context, resolved)
        }
        val isAuthControl = egress.trafficClass == NetworkTrafficClass.AuthControl
        val isGithubSearch = isGithub && egress.source == NetworkSource.Search
        val accountScoped =
            isAuthControl ||
                egress.credentialGroup.contains(AUTH_MARKER) ||
                (isGithub && (signal.remaining == 0 || resolved.stopAutoRetry))
        adapterCooldowns[key] =
            AdapterCooldown(
                untilMonotonicMs = nowMs + resolved.durationMs,
                isAccountScoped = accountScoped,
            )
        publishAdapterCooldownSnapshot()
        if (affectsSharedHost && !isAuthControl && !isGithubSearch) {
            connectivity.markRateLimitedHost(egress.host)
            channelGate.onRateLimited(egress.host)
        }
    }

    private fun nextHeaderlessGithubStrikes(
        key: CooldownKey,
        isGithub: Boolean,
        signal: AdapterSignal.RateLimited,
    ): Int {
        val hasExplicitHeader =
            !signal.retryAfterHeader.isNullOrBlank() ||
                signal.retryAfterSeconds != null ||
                ((signal.remaining == null || signal.remaining == 0) && (signal.resetEpochSeconds ?: 0L) > 0L)
        return if (isGithub && !hasExplicitHeader) {
            ((headerlessGithubStrikes[key] ?: 0) + 1).also { headerlessGithubStrikes[key] = it }
        } else {
            headerlessGithubStrikes.remove(key)
            1
        }
    }

    private fun resolveRateLimitDuration(
        isGithub: Boolean,
        signal: AdapterSignal.RateLimited,
        strikes: Int,
    ): RateLimitDurationResolver.ResolvedCooldown {
        val maxCap =
            if (isGithub) {
                RateLimitDurationResolver.GITHUB_MAX_COOLDOWN_MS
            } else {
                RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS
            }
        return RateLimitDurationResolver.resolve(
            retryAfterHeader = signal.retryAfterHeader,
            retryAfterSeconds = signal.retryAfterSeconds,
            resetEpochSeconds = signal.resetEpochSeconds,
            httpDateHeader = signal.httpDateHeader,
            localWallNowMs = monotonicClock.wallNowMs(),
            maxCooldownMs = maxCap,
            remaining = signal.remaining,
            isGithub = isGithub,
            consecutiveHeaderlessAttempts = strikes,
        )
    }

    private fun reportClampedRateLimit(
        egress: NetworkEgress,
        context: NetworkAttemptContext?,
        resolved: RateLimitDurationResolver.ResolvedCooldown,
    ) {
        NetworkGatewayDiagnostics.reportFallback(
            reporter = reporter,
            fallbackKind = "RateLimitClamped",
            severity = DiagnosticSeverity.WARN,
            host = egress.host,
            detailCode = resolved.clampReason,
            operationId = context?.operationId,
            parentOperationId = context?.parentOperationId,
            stage = "network-signal",
            extraData = mapOf("effectiveMs" to resolved.durationMs.toString()),
        )
    }

    private fun publishAdapterCooldownSnapshot() {
        if (adapterCooldowns.isEmpty()) {
            adapterCooldownUntilByHost = emptyMap()
            return
        }
        val next = LinkedHashMap<String, Long>()
        for ((key, value) in adapterCooldowns) {
            if (isExcludedFromHostSnapshot(key.credentialGroup)) continue
            val prev = next[key.host]
            if (prev == null || value.untilMonotonicMs > prev) {
                next[key.host] = value.untilMonotonicMs
            }
        }
        adapterCooldownUntilByHost = next
    }

    private fun publishFreezeSnapshot() {
        activeFreezesSnapshot = activeFreezes.toMap()
    }

    private fun cooldownKey(egress: NetworkEgress): CooldownKey =
        when {
            egress.trafficClass == NetworkTrafficClass.AuthControl -> {
                CooldownKey(egress.host, "auth:${egress.host}")
            }

            egress.host == GITHUB_API_HOST && egress.source == NetworkSource.Search -> {
                CooldownKey(egress.host, "search:${egress.credentialGroup}")
            }

            else -> {
                CooldownKey(egress.host, egress.credentialGroup)
            }
        }

    // Media/mirror probe/auth groups must never collapse onto the shared host snapshot: a 429 on
    // one of them must not drop the shared-host effective cap to zero.
    private fun isExcludedFromHostSnapshot(credentialGroup: String): Boolean =
        NON_SHARED_HOST_GROUP_PREFIXES.any { credentialGroup.startsWith(it) }

    private fun reportFreezeTimeout(removed: FreezeRecord) {
        NetworkGatewayDiagnostics.reportFallback(
            reporter = reporter,
            fallbackKind = "AuthFreezeTimeoutReleased",
            severity = DiagnosticSeverity.WARN,
            outcome = "released",
            host = GITHUB_API_HOST,
            detailCode = removed.scope.name,
            stage = "auth-freeze",
        )
    }

    private data class CooldownKey(
        val host: String,
        val credentialGroup: String,
    )

    private data class AdapterCooldown(
        val untilMonotonicMs: Long,
        val isAccountScoped: Boolean,
    )

    class FreezeRecord(
        val id: Long,
        val scope: AuthFreezeLease.Scope,
        val expiresAtMonotonicMs: Long,
        @Volatile
        var active: Boolean = true,
    )

    private companion object {
        const val GITHUB_API_HOST = "api.github.com"
        const val AUTH_MARKER = ":auth#"
        val NON_SHARED_HOST_GROUP_PREFIXES = listOf("media:", "mirror-probe:", "auth:", "search:")
    }
}
