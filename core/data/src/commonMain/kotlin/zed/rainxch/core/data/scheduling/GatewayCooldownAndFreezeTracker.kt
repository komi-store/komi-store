package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import kotlin.concurrent.Volatile

// Owns AuthFreezeLease records and adapter-reported host cooldowns for DefaultNetworkGateway.
@Suppress("TooManyFunctions")
internal class GatewayCooldownAndFreezeTracker(
    private val cooldownSource: EgressCooldownSource,
    private val monotonicClock: MonotonicClock,
    private val reporter: DiagnosticReporter,
) {
    private val adapterCooldowns = mutableMapOf<CooldownKey, AdapterCooldown>()
    private val activeFreezes = mutableMapOf<Long, FreezeRecord>()

    @Volatile
    private var activeFreezesSnapshot: Map<Long, FreezeRecord> = emptyMap()

    private var nextFreezeId = 1L
    private var cooldownExpiryJob: Job? = null
    private var scheduledExpiryAtMs: Long? = null
    private var stalledExpiryAtMs: Long? = null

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

    fun earliestActiveCooldownUntilMs(nowMs: Long): Long? {
        val adapterEarliest =
            adapterCooldowns.values
                .asSequence()
                .map { it.untilMonotonicMs }
                .filter { nowMs < it }
                .minOrNull()
        val sourceEarliest = cooldownSource.activeCooldownExpiriesMs(nowMs).filter { nowMs < it }.minOrNull()
        return listOfNotNull(adapterEarliest, sourceEarliest).minOrNull()
    }

    fun scheduleExpiryRefresh(
        nowMs: Long,
        coroScope: CoroutineScope?,
        delayFn: suspend (Long) -> Unit,
        onExpired: suspend (Long) -> Unit,
    ) {
        val earliest = earliestActiveCooldownUntilMs(nowMs)
        if (earliest == null) {
            cooldownExpiryJob?.cancel()
            cooldownExpiryJob = null
            scheduledExpiryAtMs = null
            stalledExpiryAtMs = null
        } else {
            val needsReschedule = cooldownExpiryJob?.isActive != true || scheduledExpiryAtMs != earliest
            if (coroScope != null && earliest != stalledExpiryAtMs && needsReschedule) {
                cooldownExpiryJob?.cancel()
                scheduledExpiryAtMs = earliest
                val waitMs = (earliest - nowMs).coerceAtLeast(1L)
                cooldownExpiryJob =
                    coroScope.launch {
                        delayFn(waitMs)
                        onExpired(earliest)
                    }
            }
        }
    }

    fun markExpiryStalled(targetExpiryMs: Long) {
        stalledExpiryAtMs = targetExpiryMs
        scheduledExpiryAtMs = null
        cooldownExpiryJob = null
    }

    fun clearExpiryStall() {
        stalledExpiryAtMs = null
        scheduledExpiryAtMs = null
        cooldownExpiryJob = null
    }

    // Thread-safe host cooldown probe against immutable adapter snapshot plus synchronized cooldownSource.
    fun isHostCooldownBlocked(
        host: String,
        nowMs: Long,
    ): Boolean {
        val adapterBlocked = adapterCooldownUntilByHost[host]?.let { nowMs < it } == true
        return adapterBlocked || cooldownSource.isHostCoolingDown(host, nowMs)
    }

    fun clearNonAccountCooldowns() {
        adapterCooldowns.entries.removeAll { !it.value.isAccountScoped }
        publishAdapterCooldownSnapshot()
    }

    fun isAuthFrozenFor(egress: NetworkEgress): Boolean =
        egress.host == GITHUB_API_HOST &&
            egress.trafficClass != NetworkTrafficClass.BulkTransfer &&
            egress.trafficClass != NetworkTrafficClass.AuthControl &&
            activeFreezesSnapshot.values.any { it.active && it.scope == AuthFreezeLease.Scope.GitHubApi }

    @Suppress("LongParameterList")
    fun createFreeze(
        scope: AuthFreezeLease.Scope,
        nowMs: Long,
        timeoutMs: Long,
        coroScope: CoroutineScope?,
        activeControlCount: Int,
        config: NetworkGatewayConfig,
        onTimeout: suspend (Long) -> Unit,
    ): FreezeRecord {
        val freezeId = nextFreezeId++
        val created = FreezeRecord(freezeId, scope, nowMs + timeoutMs)
        activeFreezes[freezeId] = created
        publishFreezeSnapshot()
        created.timeoutJob =
            coroScope?.launch {
                delay(timeoutMs)
                onTimeout(freezeId)
            }
        NetworkGatewayDiagnostics.reportAuthFreezeLifecycle(
            reporter,
            freezeId,
            acquired = true,
            activeControlCount,
            config,
        )
        return created
    }

    fun releaseFreeze(
        freezeId: Long,
        activeControlCount: Int,
        config: NetworkGatewayConfig,
    ): Boolean {
        val removed = activeFreezes.remove(freezeId) ?: return false
        removed.active = false
        removed.timeoutJob?.cancel()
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
            removed.timeoutJob?.cancel()
            reportFreezeTimeout(removed)
        }
        publishFreezeSnapshot()
        return true
    }

    fun releaseFreezeByTimeout(freezeId: Long): Boolean {
        val removed = activeFreezes.remove(freezeId) ?: return false
        removed.active = false
        publishFreezeSnapshot()
        reportFreezeTimeout(removed)
        return true
    }

    fun effectiveCooldown(
        egress: NetworkEgress,
        nowMs: Long,
    ): ActiveCooldown? {
        val sourceCooldown = cooldownSource.activeCooldownFor(egress, nowMs)
        val key = cooldownKey(egress)
        val adapterEntry = adapterCooldowns[key]
        val adapterCooldown =
            if (adapterEntry != null && nowMs < adapterEntry.untilMonotonicMs) {
                ActiveCooldown(
                    adapterEntry.untilMonotonicMs,
                    adapterEntry.untilMonotonicMs - nowMs,
                    adapterEntry.isAccountScoped,
                    false,
                    null,
                    false,
                )
            } else {
                if (adapterEntry != null) {
                    adapterCooldowns.remove(key)
                    publishAdapterCooldownSnapshot()
                }
                null
            }
        return listOfNotNull(sourceCooldown, adapterCooldown).maxByOrNull { it.untilMonotonicMs }
    }

    // Read-only view for waiter wake classification; never prunes or emits diagnostics.
    fun previewEffectiveCooldown(
        egress: NetworkEgress,
        nowMs: Long,
    ): ActiveCooldown? {
        val sourceCooldown = cooldownSource.previewCooldownFor(egress, nowMs)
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
        val maxCap =
            if (egress.host == GITHUB_API_HOST) {
                RateLimitDurationResolver.GITHUB_MAX_COOLDOWN_MS
            } else {
                RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS
            }
        val resolved =
            RateLimitDurationResolver.resolve(
                retryAfterHeader = signal.retryAfterHeader,
                retryAfterSeconds = signal.retryAfterSeconds,
                resetEpochSeconds = signal.resetEpochSeconds,
                httpDateHeader = signal.httpDateHeader,
                localWallNowMs = monotonicClock.wallNowMs(),
                maxCooldownMs = maxCap,
            )
        if (resolved.wasClamped) {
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
        val isAuthControl = egress.trafficClass == NetworkTrafficClass.AuthControl
        adapterCooldowns[cooldownKey(egress)] =
            AdapterCooldown(
                untilMonotonicMs = nowMs + resolved.durationMs,
                isAccountScoped = isAuthControl || egress.credentialGroup.contains(AUTH_MARKER),
            )
        publishAdapterCooldownSnapshot()
        if (affectsSharedHost && !isAuthControl) {
            connectivity.markRateLimitedHost(egress.host)
            channelGate.onRateLimited(egress.host)
        }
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
        if (egress.trafficClass == NetworkTrafficClass.AuthControl) {
            CooldownKey(egress.host, "auth:${egress.host}")
        } else {
            CooldownKey(egress.host, egress.credentialGroup)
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
        var timeoutJob: Job? = null,
    )

    private companion object {
        const val GITHUB_API_HOST = "api.github.com"
        const val AUTH_MARKER = ":auth#"
        val NON_SHARED_HOST_GROUP_PREFIXES = listOf("media:", "mirror-probe:", "auth:")
    }
}
