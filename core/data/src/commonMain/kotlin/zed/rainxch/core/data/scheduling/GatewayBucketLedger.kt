package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow

// Owns ControlPool + 4-pool elastic DataPool counters, same-host UI floor counters, per-source
// counters, credential-group request windows, and active leases with all-or-nothing rollback.
@Suppress("TooManyFunctions")
internal class GatewayBucketLedger {
    private val activeLeases = mutableMapOf<Long, LeaseRecord>()
    private val bucketCounts = mutableMapOf<BucketKey, Int>()
    private val poolCounts = mutableMapOf<DataPoolKind, Int>()
    private val hostUiCounts = mutableMapOf<String, Int>()
    private val hostNonUiCounts = mutableMapOf<String, Int>()
    private val sourceKeyActiveSnapshot = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val foregroundActiveSnapshot = MutableStateFlow(0)
    private val requestWindows = mutableMapOf<String, ArrayDeque<Long>>()
    private var nextLeaseId = 1L
    var activeControlCount: Int = 0
        private set

    fun activeGlobalCount(): Int = bucketCounts[BucketKey.Global] ?: 0

    fun activePoolCount(pool: DataPoolKind): Int = poolCounts[pool] ?: 0

    fun activeCountForSource(sourceKey: String): Int = sourceKeyActiveSnapshot.value[sourceKey] ?: 0

    fun hasActiveForegroundWork(): Boolean = foregroundActiveSnapshot.value > 0

    private fun refreshForegroundSnapshot() {
        foregroundActiveSnapshot.value = activeControlCount + (poolCounts[DataPoolKind.InteractiveUi] ?: 0)
    }

    fun reserveControlPool(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        config: NetworkGatewayConfig,
        holderJob: Job?,
        onLeak: (Long) -> Unit,
    ): NetworkGateway.Admission {
        if (activeControlCount >= config.controlPoolMaxConcurrent) {
            return NetworkGateway.Admission.WaitSignal(
                bucketId = "pool:control",
                reason = "pool:control:$activeControlCount/${config.controlPoolMaxConcurrent}",
            )
        }
        activeControlCount += 1
        refreshForegroundSnapshot()
        val lease =
            registerLease(
                LeaseSpec(
                    egress = egress,
                    context = context,
                    isControlPool = true,
                    pool = null,
                    bucketKeys = emptyList(),
                    trafficClass = egress.trafficClass,
                    holderJob = holderJob,
                    onLeak = onLeak,
                ),
            )
        return NetworkGateway.Admission.Grant(lease)
    }

    @Suppress("ReturnCount", "LongParameterList")
    fun checkDataCapacity(
        egress: NetworkEgress,
        pool: DataPoolKind,
        config: NetworkGatewayConfig,
        effectiveHostCap: Int,
        effectiveSourceCap: Int,
    ): BlockedBucket? {
        val budgets = GatewayPoolLedger.resolveBudgets(config)
        GatewayPoolLedger
            .checkPoolAdmission(
                pool = pool,
                totalDataCap = config.globalMaxConcurrent,
                budgets = budgets,
                activeByPool = ::activePoolCount,
            )?.let { return BlockedBucket(it.bucketId, it.active, it.cap) }

        GatewayPoolLedger
            .checkHostAdmission(
                host = egress.host,
                pool = pool,
                effectiveHostCap = effectiveHostCap,
                hostUiActive = hostUiCounts[egress.host] ?: 0,
                hostNonUiActive = hostNonUiCounts[egress.host] ?: 0,
            )?.let { return BlockedBucket(it.bucketId, it.active, it.cap) }

        val sourceActive = bucketCounts[BucketKey.LogicalSource(egress.sourceKey)] ?: 0
        if (sourceActive >= effectiveSourceCap) {
            return BlockedBucket("source:${egress.sourceKey}", sourceActive, effectiveSourceCap)
        }

        val groupCap = config.credentialGroupCap(egress.credentialGroup)
        val groupActive = bucketCounts[BucketKey.CredentialGroup(egress.credentialGroup)] ?: 0
        if (groupActive >= groupCap) {
            return BlockedBucket("group:${egress.credentialGroup}", groupActive, groupCap)
        }

        return checkOverrideCaps(egress, config)
    }

    private fun checkOverrideCaps(
        egress: NetworkEgress,
        config: NetworkGatewayConfig,
    ): BlockedBucket? {
        val trafficBlocked =
            config.trafficClassOverrides[egress.trafficClass]?.let { cap ->
                val active = bucketCounts[BucketKey.TrafficClass(egress.trafficClass)] ?: 0
                if (active >= cap) BlockedBucket("traffic:${egress.trafficClass.name}", active, cap) else null
            }
        val sourceBlocked =
            config.sourceOverrides[egress.source]?.let { cap ->
                val active = bucketCounts[BucketKey.Source(egress.source)] ?: 0
                if (active >= cap) BlockedBucket("source:${egress.source.name}", active, cap) else null
            }
        return trafficBlocked ?: sourceBlocked
    }

    fun peekRequestWindowDeferUntil(
        windowKey: String,
        nowMs: Long,
        requestsPerWindow: Int,
        requestWindowMs: Long,
    ): Long? {
        val window = requestWindows[windowKey] ?: return null
        pruneWindow(window, nowMs, requestWindowMs)
        return if (window.size >= requestsPerWindow) window.first() + requestWindowMs else null
    }

    // Pure preview variant: never prunes the stored timestamps, so wake classification cannot
    // mutate the window that the subsequent real admission will inspect.
    fun previewRequestWindowDeferUntil(
        windowKey: String,
        nowMs: Long,
        requestsPerWindow: Int,
        requestWindowMs: Long,
    ): Long? {
        val window = requestWindows[windowKey] ?: return null
        val active = window.filter { nowMs - it < requestWindowMs }
        return if (active.size >= requestsPerWindow) active.first() + requestWindowMs else null
    }

    @Suppress("TooGenericExceptionCaught")
    fun reserveDataBucketsAndWindow(request: DataReserveRequest): DataReservation {
        val keys =
            listOf(
                BucketKey.Global,
                BucketKey.Host(request.egress.host),
                BucketKey.LogicalSource(request.egress.sourceKey),
                BucketKey.CredentialGroup(request.egress.credentialGroup),
                BucketKey.TrafficClass(request.egress.trafficClass),
                BucketKey.Source(request.egress.source),
            )
        val reserved = ArrayList<BucketKey>(keys.size)
        var poolCounted = false
        try {
            for (key in keys) {
                increment(key)
                reserved.add(key)
            }
            incrementPoolAndHost(request.pool, request.egress.host)
            poolCounted = true

            val window = requestWindows.getOrPut(request.windowKey) { ArrayDeque() }
            pruneWindow(window, request.nowMs, request.requestWindowMs)
            if (window.size >= request.requestsPerWindow) {
                val earliestExpiryMs = window.first() + request.requestWindowMs
                rollback(reserved, request.pool, request.egress.host, poolCounted)
                return DataReservation(
                    admission =
                        NetworkGateway.Admission.DeferUntil(
                            monotonicAtMs = earliestExpiryMs,
                            reason = "${request.windowKey}:window ${window.size}/${request.requestsPerWindow}",
                        ),
                    rolledBack = true,
                )
            }
            window.addLast(request.nowMs)
            val lease =
                registerLease(
                    LeaseSpec(
                        egress = request.egress,
                        context = request.context,
                        isControlPool = false,
                        pool = request.pool,
                        bucketKeys = reserved,
                        trafficClass = request.egress.trafficClass,
                        holderJob = request.holderJob,
                        onLeak = request.onLeak,
                    ),
                )
            return DataReservation(admission = NetworkGateway.Admission.Grant(lease), rolledBack = false)
        } catch (error: Exception) {
            rollback(reserved, request.pool, request.egress.host, poolCounted)
            throw error
        }
    }

    fun releaseLease(
        leaseId: Long,
        disposeHandle: Boolean,
    ): LeaseRecord? {
        val record = activeLeases.remove(leaseId) ?: return null
        if (disposeHandle) record.completionHandle?.dispose()
        if (record.isControlPool) {
            activeControlCount = maxOf(0, activeControlCount - 1)
            refreshForegroundSnapshot()
        } else {
            for (key in record.bucketKeys) decrement(key)
            record.pool?.let { decrementPoolAndHost(it, record.host) }
        }
        return record
    }

    private fun rollback(
        reserved: List<BucketKey>,
        pool: DataPoolKind,
        host: String,
        poolCounted: Boolean,
    ) {
        if (poolCounted) decrementPoolAndHost(pool, host)
        for (key in reserved) decrement(key)
    }

    private fun incrementPoolAndHost(
        pool: DataPoolKind,
        host: String,
    ) {
        poolCounts[pool] = (poolCounts[pool] ?: 0) + 1
        if (pool == DataPoolKind.InteractiveUi) {
            hostUiCounts[host] = (hostUiCounts[host] ?: 0) + 1
            refreshForegroundSnapshot()
        } else {
            hostNonUiCounts[host] = (hostNonUiCounts[host] ?: 0) + 1
        }
    }

    private fun decrementPoolAndHost(
        pool: DataPoolKind,
        host: String,
    ) {
        val nextPool = (poolCounts[pool] ?: 0) - 1
        if (nextPool <= 0) poolCounts.remove(pool) else poolCounts[pool] = nextPool
        val hostMap = if (pool == DataPoolKind.InteractiveUi) hostUiCounts else hostNonUiCounts
        val nextHost = (hostMap[host] ?: 0) - 1
        if (nextHost <= 0) hostMap.remove(host) else hostMap[host] = nextHost
        if (pool == DataPoolKind.InteractiveUi) {
            refreshForegroundSnapshot()
        }
    }

    fun activeLease(leaseId: Long): LeaseRecord? = activeLeases[leaseId]

    fun reclaimZombieLease(leaseId: Long): LeaseRecord? {
        val record = activeLeases[leaseId] ?: return null
        record.isZombie = true
        return releaseLease(leaseId, disposeHandle = false)
    }

    private fun registerLease(spec: LeaseSpec): NetworkGateway.Lease {
        val leaseId = nextLeaseId++
        val record =
            LeaseRecord(
                id = leaseId,
                host = spec.egress.host,
                operationId = spec.context.operationId,
                parentOperationId = spec.context.parentOperationId,
                isControlPool = spec.isControlPool,
                pool = spec.pool,
                bucketKeys = spec.bucketKeys,
                trafficClass = spec.egress.trafficClass,
            )
        activeLeases[leaseId] = record
        // Hardware-bind lease cleanup to the holding coroutine Job so forgotten releases never leak slots.
        record.completionHandle = spec.holderJob?.invokeOnCompletion { spec.onLeak(leaseId) }
        return NetworkGateway.Lease(leaseId)
    }

    private fun pruneWindow(
        window: ArrayDeque<Long>,
        nowMs: Long,
        windowMs: Long,
    ) {
        while (true) {
            val first = window.firstOrNull() ?: return
            if (nowMs - first < windowMs) return
            window.removeFirst()
        }
    }

    private fun increment(key: BucketKey) {
        val next = (bucketCounts[key] ?: 0) + 1
        bucketCounts[key] = next
        if (key is BucketKey.LogicalSource) {
            sourceKeyActiveSnapshot.value = sourceKeyActiveSnapshot.value + (key.sourceKey to next)
        }
    }

    private fun decrement(key: BucketKey) {
        val count = bucketCounts[key] ?: return
        if (count <= 1) {
            bucketCounts.remove(key)
            if (key is BucketKey.LogicalSource) {
                sourceKeyActiveSnapshot.value = sourceKeyActiveSnapshot.value - key.sourceKey
            }
        } else {
            val next = count - 1
            bucketCounts[key] = next
            if (key is BucketKey.LogicalSource) {
                sourceKeyActiveSnapshot.value = sourceKeyActiveSnapshot.value + (key.sourceKey to next)
            }
        }
    }

    data class DataReserveRequest(
        val egress: NetworkEgress,
        val pool: DataPoolKind,
        val context: NetworkAttemptContext,
        val windowKey: String,
        val requestsPerWindow: Int,
        val requestWindowMs: Long,
        val nowMs: Long,
        val holderJob: Job?,
        val onLeak: (Long) -> Unit,
    )

    @Suppress("LongParameterList")
    private class LeaseSpec(
        val egress: NetworkEgress,
        val context: NetworkAttemptContext,
        val isControlPool: Boolean,
        val pool: DataPoolKind?,
        val bucketKeys: List<BucketKey>,
        val trafficClass: NetworkTrafficClass,
        val holderJob: Job?,
        val onLeak: (Long) -> Unit,
    )

    data class BlockedBucket(
        val wireName: String,
        val active: Int,
        val cap: Int,
    )

    data class DataReservation(
        val admission: NetworkGateway.Admission,
        val rolledBack: Boolean,
    )

    @Suppress("LongParameterList")
    class LeaseRecord(
        val id: Long,
        val host: String,
        val operationId: String,
        val parentOperationId: String?,
        val isControlPool: Boolean,
        val pool: DataPoolKind?,
        val bucketKeys: List<BucketKey>,
        val trafficClass: NetworkTrafficClass,
        var isZombie: Boolean = false,
        var completionHandle: DisposableHandle? = null,
    )

    sealed interface BucketKey {
        val wireName: String

        data object Global : BucketKey {
            override val wireName: String = "global"
        }

        data class Host(
            val host: String,
        ) : BucketKey {
            override val wireName: String get() = "host:$host"
        }

        data class LogicalSource(
            val sourceKey: String,
        ) : BucketKey {
            override val wireName: String get() = "source:$sourceKey"
        }

        data class CredentialGroup(
            val group: String,
        ) : BucketKey {
            override val wireName: String get() = "group:$group"
        }

        data class TrafficClass(
            val value: NetworkTrafficClass,
        ) : BucketKey {
            override val wireName: String get() = "traffic:${value.name}"
        }

        data class Source(
            val value: NetworkSource,
        ) : BucketKey {
            override val wireName: String get() = "source:${value.name}"
        }
    }
}
