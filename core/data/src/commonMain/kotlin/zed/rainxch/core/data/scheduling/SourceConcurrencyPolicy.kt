package zed.rainxch.core.data.scheduling

import zed.rainxch.core.domain.scheduling.TaskDemand

// Decouples per-source concurrency limits from custom high global concurrency (1..32) and
// drives Least-Active-Source Fair Backfill without head-of-line blocking across saturated sources.
internal object SourceConcurrencyPolicy {
    data class SourceCapacityLookup<T>(
        val activeCountOf: (String) -> Int,
        val effectiveCapOf: (T) -> Int,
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
        isDownload: Boolean = false,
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
                if (isDownload) healthyCap else minOf(ChannelGate.CAUTIOUS_MAX_CONCURRENT, healthyCap)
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
        capacity: SourceCapacityLookup<T>,
    ): T? {
        var best: T? = null
        var bestRank: RankKey? = null
        var fallback: T? = null
        var fallbackRank: FallbackRankKey? = null
        for (item in candidates) {
            val demandPriority = demandOf(item).priority
            val sourceKey = sourceKeyOf(item)
            val activeCount = sourceKey?.let(capacity.activeCountOf) ?: 0
            val effectiveCap = if (sourceKey != null) capacity.effectiveCapOf(item) else Int.MAX_VALUE
            val sequence = sequenceOf(item)
            if (sourceKey == null || (effectiveCap > 0 && activeCount < effectiveCap)) {
                val rank = RankKey(demandPriority, activeCount, sequence)
                if (bestRank == null || rank.isBetterThan(bestRank)) {
                    best = item
                    bestRank = rank
                }
            } else if (effectiveCap <= 0) {
                val rank = FallbackRankKey(demandPriority, sequence)
                if (fallbackRank == null || rank.isBetterThan(fallbackRank)) {
                    fallback = item
                    fallbackRank = rank
                }
            }
        }
        return best ?: fallback
    }

    private data class RankKey(
        val demandPriority: Int,
        val activeCount: Int,
        val sequence: Long,
    ) {
        fun isBetterThan(other: RankKey): Boolean =
            demandPriority > other.demandPriority ||
                (
                    demandPriority == other.demandPriority &&
                        (activeCount < other.activeCount || (activeCount == other.activeCount && sequence < other.sequence))
                )
    }

    private data class FallbackRankKey(
        val demandPriority: Int,
        val sequence: Long,
    ) {
        fun isBetterThan(other: FallbackRankKey): Boolean =
            demandPriority > other.demandPriority ||
                (demandPriority == other.demandPriority && sequence < other.sequence)
    }
}
