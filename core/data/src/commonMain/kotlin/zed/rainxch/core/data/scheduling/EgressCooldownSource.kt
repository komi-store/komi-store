package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import zed.rainxch.core.data.network.BackendRateLimitTracker
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.repository.RateLimitRepository

internal data class ActiveCooldown(
    val untilMonotonicMs: Long,
    val remainingMs: Long,
    val isAccountScoped: Boolean,
    val wasClamped: Boolean,
    val clampReason: String?,
    val newlyObservedClamp: Boolean,
)

// Read-only aggregate view over existing rate-limit owners (RateLimitRepository and
// BackendRateLimitTracker) projected onto MonotonicClock and isolated by credential generation.
internal interface EgressCooldownSource {
    fun activeCooldownFor(
        egress: NetworkEgress,
        nowMonotonicMs: Long,
    ): ActiveCooldown?

    fun isHostCoolingDown(
        host: String,
        nowMonotonicMs: Long,
    ): Boolean = hostCooldownUntilMs(host, nowMonotonicMs) > nowMonotonicMs

    fun hostCooldownUntilMs(
        host: String,
        nowMonotonicMs: Long,
    ): Long = 0L

    fun githubCredentialGroup(): String = "github-core:anon"

    fun forgejoCredentialGroup(host: String): String = "forgejo:${host.trim().lowercase()}:anon"

    val credentialChangeGeneration: StateFlow<Long>? get() = null

    fun activeCooldownExpiriesMs(nowMonotonicMs: Long): List<Long> = emptyList()

    fun clearNonAccountCooldowns() {}

    fun announceExhausted(
        egress: NetworkEgress,
        nowMonotonicMs: Long,
    ) {}
}

@Suppress("TooManyFunctions")
internal class DefaultEgressCooldownSource(
    private val rateLimitRepository: RateLimitRepository,
    private val credentialTracker: CredentialGenerationTracker,
    private val monotonicClock: MonotonicClock,
    private val backendSnapshotProvider: () -> BackendRateLimitTracker.Snapshot = { BackendRateLimitTracker.snapshot() },
    private val onClearBackendTracker: () -> Unit = { BackendRateLimitTracker.clear() },
    scope: CoroutineScope? = null,
) : EgressCooldownSource {
    private val lock = Any()
    private val githubRepoSlot = CachedCooldownSlot()
    private val githubSearchSlot = CachedCooldownSlot()
    private val backendRepoSlot = CachedCooldownSlot()
    private val backendTrackerSlot = CachedCooldownSlot()
    private var lastBackendSnapshot: BackendRateLimitTracker.Snapshot? = null

    init {
        if (scope != null) {
            scope.launch {
                rateLimitRepository.rateLimitState.collect { info ->
                    synchronized(lock) {
                        syncRepoProjectionLocked(info, monotonicClock.nowMs())
                    }
                }
            }
        }
    }

    override fun activeCooldownFor(
        egress: NetworkEgress,
        nowMonotonicMs: Long,
    ): ActiveCooldown? =
        synchronized(lock) {
            cooldownForLocked(egress, nowMonotonicMs, consumeClampReport = true)
        }

    override fun clearNonAccountCooldowns() {
        synchronized(lock) {
            onClearBackendTracker()
            lastBackendSnapshot = null
            backendTrackerSlot.clear()
            backendRepoSlot.clear()
            val info = rateLimitRepository.getCurrentRateLimit()
            val isAnonGithub = credentialTracker.githubCredentialGroup().endsWith(ANON_SUFFIX)
            if (info != null && (info.resource == BACKEND_GROUP || isAnonGithub)) {
                rateLimitRepository.clear()
                githubRepoSlot.clear()
                githubSearchSlot.clear()
            } else if (isAnonGithub) {
                githubRepoSlot.clear()
                githubSearchSlot.clear()
            }
        }
    }

    // The last allowed answer already starts the pause, so no 403 follows that would announce it.
    override fun announceExhausted(
        egress: NetworkEgress,
        nowMonotonicMs: Long,
    ) {
        val info =
            synchronized(lock) {
                githubSlotsFor(egress)
                    .firstOrNull { it.isActiveAt(nowMonotonicMs) && !it.isAnnounced }
                    ?.also { it.isAnnounced = true }
                    ?.lastInfo
            }
        if (info != null) rateLimitRepository.updateRateLimit(info, notifyExhausted = true)
    }

    private fun cooldownForLocked(
        egress: NetworkEgress,
        nowMonotonicMs: Long,
        consumeClampReport: Boolean,
    ): ActiveCooldown? =
        when {
            egress.credentialGroup.startsWith(GITHUB_GROUP_PREFIX) -> {
                githubCooldownLocked(egress, nowMonotonicMs, consumeClampReport)
            }

            egress.credentialGroup == BACKEND_GROUP -> {
                backendCooldownLocked(nowMonotonicMs, consumeClampReport)
            }

            else -> {
                null
            }
        }

    override fun hostCooldownUntilMs(
        host: String,
        nowMonotonicMs: Long,
    ): Long =
        synchronized(lock) {
            when (host) {
                GITHUB_API_HOST -> {
                    val current = rateLimitRepository.getCurrentRateLimit()
                    syncRepoProjectionLocked(current, nowMonotonicMs)
                    val group = credentialTracker.githubCredentialGroup()
                    if (githubRepoSlot.originGroup == group) {
                        githubRepoSlot.untilMonotonicMs?.takeIf { nowMonotonicMs < it } ?: 0L
                    } else {
                        0L
                    }
                }

                UpdateEgress.BACKEND_HOST -> {
                    syncBackendTrackerProjectionLocked(backendSnapshotProvider(), nowMonotonicMs)
                    val repoInfo = rateLimitRepository.getCurrentRateLimit()
                    syncRepoProjectionLocked(repoInfo, nowMonotonicMs)
                    val trackerUntil = backendTrackerSlot.untilMonotonicMs?.takeIf { nowMonotonicMs < it } ?: 0L
                    val repoUntil =
                        if (repoInfo != null && repoInfo.resource == BACKEND_GROUP) {
                            backendRepoSlot.untilMonotonicMs?.takeIf { nowMonotonicMs < it } ?: 0L
                        } else {
                            0L
                        }
                    maxOf(trackerUntil, repoUntil)
                }

                else -> {
                    0L
                }
            }
        }

    override fun githubCredentialGroup(): String = credentialTracker.githubCredentialGroup()

    override fun forgejoCredentialGroup(host: String): String = credentialTracker.forgejoCredentialGroup(host)

    override val credentialChangeGeneration: StateFlow<Long>
        get() = credentialTracker.changeGeneration

    override fun activeCooldownExpiriesMs(nowMonotonicMs: Long): List<Long> =
        synchronized(lock) {
            val current = rateLimitRepository.getCurrentRateLimit()
            syncRepoProjectionLocked(current, nowMonotonicMs)
            syncBackendTrackerProjectionLocked(backendSnapshotProvider(), nowMonotonicMs)
            val group = credentialTracker.githubCredentialGroup()
            val githubExpiries =
                listOf(githubRepoSlot, githubSearchSlot)
                    .filter { it.originGroup == group }
                    .mapNotNull { slot -> slot.untilMonotonicMs?.takeIf { nowMonotonicMs < it } }
            val backendRepoUntil =
                backendRepoSlot.untilMonotonicMs?.takeIf { nowMonotonicMs < it }
            val backendTrackerUntil = backendTrackerSlot.untilMonotonicMs?.takeIf { nowMonotonicMs < it }
            val backendUntil = listOfNotNull(backendRepoUntil, backendTrackerUntil).maxOrNull()
            githubExpiries + listOfNotNull(backendUntil)
        }

    private fun githubCooldownLocked(
        egress: NetworkEgress,
        nowMonotonicMs: Long,
        consumeClampReport: Boolean,
    ): ActiveCooldown? {
        syncRepoProjectionLocked(rateLimitRepository.getCurrentRateLimit(), nowMonotonicMs)
        return githubSlotsFor(egress)
            .mapNotNull { slot ->
                // GitHub's own quota exhaustion always waits and shows reset time even on manual Retry.
                val isGithubQuotaExhausted = slot.lastInfo?.let { it.isExhausted && it.remaining <= 0 } == true
                slot.toActiveCooldown(
                    nowMonotonicMs = nowMonotonicMs,
                    isAccountScoped = egress.credentialGroup.contains(AUTH_MARKER) || isGithubQuotaExhausted,
                    consumeClampReport = consumeClampReport,
                )
            }.maxByOrNull { it.untilMonotonicMs }
    }

    private fun githubSlotsFor(egress: NetworkEgress): List<CachedCooldownSlot> {
        // GitHub counts searches on their own, so a used up search limit only pauses searches.
        val slots =
            if (egress.source == NetworkSource.Search) listOf(githubRepoSlot, githubSearchSlot) else listOf(githubRepoSlot)
        // Logging in or rotating a token changes the credential generation, isolating old cooldowns.
        return slots.filter { it.originGroup == egress.credentialGroup }
    }

    private fun backendCooldownLocked(
        nowMonotonicMs: Long,
        consumeClampReport: Boolean,
    ): ActiveCooldown? {
        syncBackendTrackerProjectionLocked(backendSnapshotProvider(), nowMonotonicMs)
        val trackerCooldown =
            backendTrackerSlot.toActiveCooldown(
                nowMonotonicMs,
                isAccountScoped = false,
                consumeClampReport = consumeClampReport,
            )

        val repoInfo = rateLimitRepository.getCurrentRateLimit()
        syncRepoProjectionLocked(repoInfo, nowMonotonicMs)
        val repoCooldown =
            backendRepoSlot.toActiveCooldown(
                nowMonotonicMs,
                isAccountScoped = false,
                consumeClampReport = consumeClampReport,
            )

        return listOfNotNull(trackerCooldown, repoCooldown).maxByOrNull { it.untilMonotonicMs }
    }

    private fun syncRepoProjectionLocked(
        current: RateLimitInfo?,
        nowMonotonicMs: Long,
    ) {
        when {
            current == null -> {
                githubRepoSlot.clear()
                githubSearchSlot.clear()
                backendRepoSlot.clear()
            }

            current.resource in GITHUB_RESOURCES || current.resource == GITHUB_SEARCH_RESOURCE -> {
                syncRepoSlotLocked(
                    slot = if (current.resource == GITHUB_SEARCH_RESOURCE) githubSearchSlot else githubRepoSlot,
                    current = current,
                    originGroup = credentialTracker.githubCredentialGroup(),
                    maxCooldownMs = RateLimitDurationResolver.GITHUB_MAX_COOLDOWN_MS,
                    nowMonotonicMs = nowMonotonicMs,
                )
            }

            current.resource == BACKEND_GROUP -> {
                syncRepoSlotLocked(
                    slot = backendRepoSlot,
                    current = current,
                    originGroup = BACKEND_GROUP,
                    maxCooldownMs = RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS,
                    nowMonotonicMs = nowMonotonicMs,
                )
            }
        }
    }

    private fun syncRepoSlotLocked(
        slot: CachedCooldownSlot,
        current: RateLimitInfo,
        originGroup: String,
        maxCooldownMs: Long,
        nowMonotonicMs: Long,
    ) {
        if (current == slot.lastInfo) return
        slot.lastInfo = current
        slot.originGroup = originGroup
        slot.clampReported = false
        slot.isAnnounced = false
        if (!current.isExhausted) {
            slot.untilMonotonicMs = null
            slot.wasClamped = false
            slot.clampReason = null
            return
        }
        val isGithub = maxCooldownMs >= RateLimitDurationResolver.GITHUB_MAX_COOLDOWN_MS
        val resolved =
            RateLimitDurationResolver.resolve(
                retryAfterHeader = current.retryAfterHeader,
                retryAfterSeconds = current.retryAfterSeconds,
                resetEpochSeconds = current.resetTimestamp.takeIf { it > 0L },
                httpDateHeader = current.serverDateHeader,
                localWallNowMs = monotonicClock.wallNowMs(),
                maxCooldownMs = maxCooldownMs,
                remaining = current.remaining,
                isGithub = isGithub,
            )
        slot.untilMonotonicMs = nowMonotonicMs + resolved.durationMs
        slot.wasClamped = resolved.wasClamped
        slot.clampReason = resolved.clampReason
    }

    private fun syncBackendTrackerProjectionLocked(
        snapshot: BackendRateLimitTracker.Snapshot,
        nowMonotonicMs: Long,
    ) {
        if (snapshot == lastBackendSnapshot) return
        lastBackendSnapshot = snapshot
        backendTrackerSlot.clampReported = false
        val limited = snapshot.isRateLimited || (snapshot.remaining != null && snapshot.remaining <= 0)
        if (!limited) {
            backendTrackerSlot.untilMonotonicMs = null
            backendTrackerSlot.wasClamped = false
            backendTrackerSlot.clampReason = null
            return
        }
        val wallNow = monotonicClock.wallNowMs()
        val recordedWall = snapshot.recordedAtEpochMs ?: wallNow
        val resolved =
            RateLimitDurationResolver.resolve(
                retryAfterHeader = snapshot.retryAfterHeader,
                resetEpochSeconds = snapshot.resetEpochSec,
                httpDateHeader = snapshot.httpDateHeader,
                localWallNowMs = recordedWall,
                maxCooldownMs = RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS,
                remaining = snapshot.remaining,
                isGithub = false,
            )
        val elapsedSinceRecord = (wallNow - recordedWall).coerceAtLeast(0L)
        val remaining = (resolved.durationMs - elapsedSinceRecord).coerceAtLeast(0L)
        backendTrackerSlot.untilMonotonicMs = if (remaining > 0L) nowMonotonicMs + remaining else null
        backendTrackerSlot.wasClamped = resolved.wasClamped
        backendTrackerSlot.clampReason = resolved.clampReason
    }

    private class CachedCooldownSlot {
        var lastInfo: RateLimitInfo? = null
        var originGroup: String? = null
        var untilMonotonicMs: Long? = null
        var wasClamped: Boolean = false
        var clampReason: String? = null
        var clampReported: Boolean = false
        var isAnnounced: Boolean = false

        fun clear() {
            lastInfo = null
            originGroup = null
            untilMonotonicMs = null
            wasClamped = false
            clampReason = null
            clampReported = false
            isAnnounced = false
        }

        fun isActiveAt(nowMonotonicMs: Long): Boolean = untilMonotonicMs?.let { nowMonotonicMs < it } == true

        fun toActiveCooldown(
            nowMonotonicMs: Long,
            isAccountScoped: Boolean,
            consumeClampReport: Boolean = true,
        ): ActiveCooldown? =
            untilMonotonicMs?.takeIf { nowMonotonicMs < it }?.let { until ->
                val newlyClamped = wasClamped && !clampReported
                if (newlyClamped && consumeClampReport) clampReported = true
                ActiveCooldown(
                    untilMonotonicMs = until,
                    remainingMs = until - nowMonotonicMs,
                    isAccountScoped = isAccountScoped,
                    wasClamped = wasClamped,
                    clampReason = clampReason,
                    newlyObservedClamp = newlyClamped && consumeClampReport,
                )
            }
    }

    private companion object {
        const val GITHUB_API_HOST = "api.github.com"
        const val GITHUB_GROUP_PREFIX = "github-core:"
        const val BACKEND_GROUP = "backend"
        const val AUTH_MARKER = ":auth#"
        const val ANON_SUFFIX = ":anon"
        const val GITHUB_SEARCH_RESOURCE = "search"
        val GITHUB_RESOURCES = setOf("core", "graphql")
    }
}
