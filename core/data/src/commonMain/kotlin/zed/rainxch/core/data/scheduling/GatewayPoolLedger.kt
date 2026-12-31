package zed.rainxch.core.data.scheduling

import zed.rainxch.core.domain.scheduling.TaskDemand

enum class DataPoolKind(
    val wireName: String,
) {
    InteractiveUi("interactiveUi"),
    MediaProbe("mediaProbe"),
    BulkTransfer("bulkTransfer"),
    BatchScan("batchScan"),
}

data class PoolBudget(
    val minGuaranteed: Int,
    val maxTotal: Int,
)

// Stateless algebraic bulkhead ledger: each data pool owns a guaranteed floor and shares the
// remaining SharedElasticRegion; releasing any lease decrements pool.active and naturally returns
// shared capacity first without per-lease tagging or drift.
internal object GatewayPoolLedger {
    data class PoolBlock(
        val bucketId: String,
        val active: Int,
        val cap: Int,
    )

    fun resolvePool(
        trafficClass: NetworkTrafficClass,
        demand: TaskDemand,
    ): DataPoolKind =
        when (trafficClass) {
            NetworkTrafficClass.InteractiveUi -> {
                DataPoolKind.InteractiveUi
            }

            NetworkTrafficClass.MediaProbe -> {
                DataPoolKind.MediaProbe
            }

            NetworkTrafficClass.BulkTransfer -> {
                DataPoolKind.BulkTransfer
            }

            NetworkTrafficClass.BatchScan -> {
                DataPoolKind.BatchScan
            }

            NetworkTrafficClass.Metadata -> {
                if (demand == TaskDemand.ForegroundNeeded) DataPoolKind.InteractiveUi else DataPoolKind.BatchScan
            }

            NetworkTrafficClass.AuthControl -> {
                DataPoolKind.InteractiveUi
            }
        }

    fun resolveBudgets(config: NetworkGatewayConfig): Map<DataPoolKind, PoolBudget> {
        val totalCap = config.globalMaxConcurrent
        if (config.poolBudgets.isNotEmpty()) {
            return DataPoolKind.entries.associateWith { kind ->
                config.poolBudgets[kind] ?: defaultBudgetFor(kind, totalCap)
            }
        }
        return DataPoolKind.entries.associateWith { kind -> defaultBudgetFor(kind, totalCap) }
    }

    fun validateCustomBudgets(
        totalDataCap: Int,
        customBudgets: Map<DataPoolKind, PoolBudget>,
    ): Boolean {
        if (customBudgets.isEmpty()) return true
        val resolved =
            DataPoolKind.entries.associateWith { kind ->
                customBudgets[kind] ?: defaultBudgetFor(kind, totalDataCap)
            }
        val eachValid =
            resolved.values.all { budget ->
                budget.minGuaranteed >= 0 &&
                    budget.maxTotal in 1..totalDataCap &&
                    budget.minGuaranteed <= budget.maxTotal
            }
        val minSum = resolved.values.sumOf { it.minGuaranteed }
        return eachValid && minSum <= totalDataCap
    }

    @Suppress("ReturnCount")
    fun checkPoolAdmission(
        pool: DataPoolKind,
        totalDataCap: Int,
        budgets: Map<DataPoolKind, PoolBudget>,
        activeByPool: (DataPoolKind) -> Int,
    ): PoolBlock? {
        val totalActive = DataPoolKind.entries.sumOf { activeByPool(it) }
        if (totalActive >= totalDataCap) {
            return PoolBlock("global", totalActive, totalDataCap)
        }
        val budget = budgets.getValue(pool)
        val poolActive = activeByPool(pool)
        if (poolActive < budget.minGuaranteed) {
            return null
        }
        if (poolActive >= budget.maxTotal) {
            return PoolBlock("pool:${pool.wireName}", poolActive, budget.maxTotal)
        }
        val minSum = budgets.values.sumOf { it.minGuaranteed }
        val sharedCapacity = (totalDataCap - minSum).coerceAtLeast(0)
        val sharedUsed =
            DataPoolKind.entries.sumOf { kind ->
                val kindActive = activeByPool(kind)
                val kindMin = budgets.getValue(kind).minGuaranteed
                (kindActive - kindMin).coerceAtLeast(0)
            }
        return if (sharedUsed < sharedCapacity) {
            null
        } else {
            PoolBlock("pool:sharedElastic", sharedUsed, sharedCapacity)
        }
    }

    @Suppress("ReturnCount", "LongParameterList")
    fun checkHostAdmission(
        host: String,
        pool: DataPoolKind,
        effectiveHostCap: Int,
        hostUiActive: Int,
        hostNonUiActive: Int,
        hostDownloadsActive: Int,
    ): PoolBlock? {
        // Downloads and API calls to one host each count against its cap on their own,
        // so running downloads never keep the pages of that host waiting.
        val total = if (pool == DataPoolKind.BulkTransfer) hostDownloadsActive else hostUiActive + hostNonUiActive
        if (total >= effectiveHostCap) {
            return PoolBlock("host:$host", total, effectiveHostCap)
        }
        if (effectiveHostCap < SAME_HOST_UI_RESERVE_MIN_CAP || pool == DataPoolKind.BulkTransfer) {
            return null
        }
        val hostSharedCap = effectiveHostCap - HOST_UI_MIN_GUARANTEED
        val hostSharedUsed = hostNonUiActive + (hostUiActive - HOST_UI_MIN_GUARANTEED).coerceAtLeast(0)
        if (pool == DataPoolKind.InteractiveUi && hostUiActive < HOST_UI_MIN_GUARANTEED) {
            return null
        }
        return if (hostSharedUsed < hostSharedCap) {
            null
        } else {
            PoolBlock("host:$host", hostSharedUsed, hostSharedCap)
        }
    }

    private fun defaultBudgetFor(
        kind: DataPoolKind,
        totalCap: Int,
    ): PoolBudget =
        when {
            totalCap <= 1 -> {
                PoolBudget(minGuaranteed = 0, maxTotal = 1)
            }

            totalCap < FULL_FOUR_POOL_MIN_TOTAL -> {
                when (kind) {
                    DataPoolKind.InteractiveUi -> PoolBudget(minGuaranteed = 1, maxTotal = totalCap)
                    DataPoolKind.MediaProbe -> PoolBudget(minGuaranteed = 0, maxTotal = totalCap)
                    DataPoolKind.BulkTransfer -> PoolBudget(minGuaranteed = 0, maxTotal = minOf(DEFAULT_BULK_MAX, totalCap))
                    DataPoolKind.BatchScan -> PoolBudget(minGuaranteed = 0, maxTotal = totalCap)
                }
            }

            else -> {
                when (kind) {
                    DataPoolKind.InteractiveUi -> PoolBudget(DEFAULT_UI_MIN, minOf(DEFAULT_UI_MAX, totalCap))
                    DataPoolKind.MediaProbe -> PoolBudget(DEFAULT_MEDIA_MIN, minOf(DEFAULT_MEDIA_MAX, totalCap))
                    DataPoolKind.BulkTransfer -> PoolBudget(DEFAULT_BULK_MIN, minOf(DEFAULT_BULK_MAX, totalCap))
                    DataPoolKind.BatchScan -> PoolBudget(DEFAULT_BATCH_MIN, totalCap)
                }
            }
        }

    const val DEFAULT_UI_MIN = 3
    const val DEFAULT_UI_MAX = 8
    const val DEFAULT_MEDIA_MIN = 2
    const val DEFAULT_MEDIA_MAX = 10
    const val DEFAULT_BULK_MIN = 1
    const val DEFAULT_BULK_MAX = 3
    const val DEFAULT_BATCH_MIN = 1
    private const val FULL_FOUR_POOL_MIN_TOTAL = 7
    private const val SAME_HOST_UI_RESERVE_MIN_CAP = 2
    private const val HOST_UI_MIN_GUARANTEED = 1
}
