package zed.rainxch.core.data.scheduling

import zed.rainxch.core.domain.scheduling.TaskDemand

// Decouples per-source concurrency limits from custom high global concurrency (1..32) and
// drives Least-Active-Source Fair Backfill without head-of-line blocking across saturated sources.
internal object SourceConcurrencyPolicy {
    data class SourceCapacityLookup(
        val activeCountOf: (String) -> Int,
        val effectiveCapOf: (String) -> Int,
    )

    @Suppress("LongParameterList")
    fun effectiveCap(
        sourceKey: String,
        host: String,
        config: NetworkGatewayConfig,
        dynamicRegistry: DynamicSourceRegistry,
        channelGate: ChannelGate,
        isCooldownBlocked: Boolean,
        nowMs: Long,
    ): Int {
        if (isCooldownBlocked) return 0
        val health = channelGate.readOnlyHealth(host, nowMs)
        val declaredSourceCap = dynamicRegistry.profileForSourceKey(sourceKey)?.maxConcurrent ?: config.sourceKeyCap(sourceKey)
        val hostHardCap = config.hostCap(host)
        val healthyCap = minOf(declaredSourceCap, hostHardCap)
        return when (health.state) {
            ChannelGate.HealthState.Suspended -> {
                0
            }

            ChannelGate.HealthState.Cautious -> {
                minOf(ChannelGate.CAUTIOUS_MAX_CONCURRENT, healthyCap)
            }

            ChannelGate.HealthState.Normal -> {
                if (health.activeZombies >= hostHardCap) 0 else healthyCap
            }
        }
    }

    fun <T> selectFairCandidate(
        candidates: List<T>,
        demandOf: (T) -> TaskDemand,
        sourceKeyOf: (T) -> String?,
        sequenceOf: (T) -> Long,
        capacity: SourceCapacityLookup,
    ): T? {
        val runnable =
            candidates
                .asSequence()
                .filter { item ->
                    val key = sourceKeyOf(item)
                    key == null || (capacity.effectiveCapOf(key) > 0 && capacity.activeCountOf(key) < capacity.effectiveCapOf(key))
                }.sortedWith(
                    compareByDescending<T> { demandOf(it).priority }
                        .thenBy { item -> sourceKeyOf(item)?.let { capacity.activeCountOf(it) } ?: 0 }
                        .thenBy { sequenceOf(it) },
                ).firstOrNull()
        if (runnable != null) return runnable

        return candidates
            .asSequence()
            .filter { item ->
                val key = sourceKeyOf(item)
                key != null && capacity.effectiveCapOf(key) <= 0
            }.sortedWith(
                compareByDescending<T> { demandOf(it).priority }
                    .thenBy { sequenceOf(it) },
            ).firstOrNull()
    }
}
