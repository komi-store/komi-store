package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import zed.rainxch.core.domain.scheduling.DynamicSourceProfile

// Zero-boxing flat bulkhead ledger: separates read-only capacity and request-window checks from
// an infallible single commit point so refusals never roll back counters or emit false pulses.
@Suppress("TooManyFunctions")
internal class GatewayBucketLedger(
    private val onLeak: (Long) -> Unit = {},
) {
    private val activeLeases = HashMap<Long, LeaseRecord>()
    private val poolActiveCounts = IntArray(DataPoolKind.entries.size)
    private val hostCounts = HashMap<String, HostSlots>()
    private val credentialGroupCounts = HashMap<String, Int>()
    private val sourceKeyCounts = HashMap<String, Int>()
    private val trafficClassCounts = IntArray(NetworkTrafficClass.entries.size)
    private val sourceCounts = IntArray(NetworkSource.entries.size)
    private val sourceKeyActiveSnapshot = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val foregroundActiveSnapshot = MutableStateFlow(0)
    private val requestWindows = HashMap<String, WindowBucket>()
    private var nextLeaseId = 1L

    var activeDataTotal: Int = 0
        private set

    var activeStaticMediaTotal: Int = 0
        private set

    var activeControlCount: Int = 0
        private set

    fun activeGlobalCount(): Int = activeDataTotal

    fun activePoolCount(pool: DataPoolKind): Int = poolActiveCounts[pool.ordinal]

    fun activeCountForSource(sourceKey: String): Int = sourceKeyActiveSnapshot.value[sourceKey] ?: 0

    fun sourceKeyActiveFlow(): StateFlow<Map<String, Int>> = sourceKeyActiveSnapshot.asStateFlow()

    fun hasActiveForegroundWork(): Boolean = foregroundActiveSnapshot.value > 0

    fun activeLease(leaseId: Long): LeaseRecord? = activeLeases[leaseId]

    fun activeLeaseCount(): Int = activeLeases.size

    private fun refreshForegroundSnapshot() {
        foregroundActiveSnapshot.value = activeControlCount + poolActiveCounts[DataPoolKind.InteractiveUi.ordinal]
    }

    fun reserveControlPool(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        config: NetworkGatewayConfig,
        holderJob: Job?,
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
                egress = egress,
                context = context,
                isControlPool = true,
                pool = null,
                holderJob = holderJob,
                onLeak = onLeak,
            )
        return NetworkGateway.Admission.Grant(lease)
    }

    fun isStaticMediaMuxCandidate(
        egress: NetworkEgress,
        config: NetworkGatewayConfig,
        channelGateHasEntry: Boolean,
    ): Boolean {
        val slots = hostCounts[egress.host]
        val apiActive = (slots?.apiUi ?: 0) + (slots?.apiNonUi ?: 0)
        return egress.trafficClass == NetworkTrafficClass.MediaProbe &&
            egress.host in STATIC_H2_MEDIA_CDN_HOSTS &&
            !config.hostOverrides.containsKey(egress.host) &&
            apiActive == 0 &&
            !channelGateHasEntry
    }

    fun effectiveStaticMediaCap(config: NetworkGatewayConfig): Int =
        if (config.globalMaxConcurrent < STATIC_MEDIA_NARROW_GLOBAL_THRESHOLD) {
            minOf(config.staticMediaPoolMaxConcurrent, maxOf(config.globalMaxConcurrent, config.globalMaxConcurrent * 2))
        } else {
            config.staticMediaPoolMaxConcurrent
        }

    @Suppress("ReturnCount")
    private fun checkStaticMediaCapacity(
        egress: NetworkEgress,
        config: NetworkGatewayConfig,
    ): BlockedBucket? {
        val staticCap = effectiveStaticMediaCap(config)
        if (activeStaticMediaTotal >= staticCap) {
            return BlockedBucket(STATIC_MEDIA_POOL_BUCKET_ID, activeStaticMediaTotal, staticCap)
        }
        val media = hostCounts[egress.host]?.media ?: 0
        if (media >= config.mediaHostMaxConcurrent) {
            return BlockedBucket("host:${egress.host}", media, config.mediaHostMaxConcurrent)
        }
        return checkOverrideCaps(egress, config)
    }

    @Suppress("ReturnCount", "LongParameterList")
    fun checkMediaCapacity(
        egress: NetworkEgress,
        config: NetworkGatewayConfig,
        effectiveApiHostCap: Int,
        channelGateHasEntry: Boolean,
    ): BlockedBucket? {
        if (isStaticMediaMuxCandidate(egress, config, channelGateHasEntry)) {
            return checkStaticMediaCapacity(egress, config)
        }
        val budgets = GatewayPoolLedger.resolveBudgets(config)
        GatewayPoolLedger
            .checkPoolAdmission(
                pool = DataPoolKind.MediaProbe,
                totalDataCap = config.globalMaxConcurrent,
                budgets = budgets,
                activeByPool = ::activePoolCount,
            )?.let { return BlockedBucket(it.bucketId, it.active, it.cap) }
        return checkMediaHostCapacity(egress, config, effectiveApiHostCap, channelGateHasEntry)
            ?: checkOverrideCaps(egress, config)
    }

    @Suppress("ReturnCount")
    private fun checkMediaHostCapacity(
        egress: NetworkEgress,
        config: NetworkGatewayConfig,
        effectiveApiHostCap: Int,
        channelGateHasEntry: Boolean,
    ): BlockedBucket? {
        val slots = hostCounts[egress.host]
        val apiUi = slots?.apiUi ?: 0
        val apiNonUi = slots?.apiNonUi ?: 0
        val media = slots?.media ?: 0
        val isSharedHost = config.hostOverrides.containsKey(egress.host) || (apiUi + apiNonUi > 0) || channelGateHasEntry
        if (!isSharedHost) {
            return if (media >= config.mediaHostMaxConcurrent) {
                BlockedBucket("host:${egress.host}", media, config.mediaHostMaxConcurrent)
            } else {
                null
            }
        }
        val totalHostCap = config.hostOverrides[egress.host] ?: maxOf(effectiveApiHostCap, config.mediaHostMaxConcurrent)
        val total = apiUi + apiNonUi + media
        return when {
            total >= totalHostCap -> {
                BlockedBucket("host:${egress.host}", total, totalHostCap)
            }

            totalHostCap >= 2 && apiUi == 0 && (apiNonUi + media) >= totalHostCap - 1 -> {
                BlockedBucket("host:${egress.host}", apiNonUi + media, totalHostCap - 1)
            }

            else -> {
                null
            }
        }
    }

    @Suppress("ReturnCount", "LongParameterList")
    fun checkDataCapacity(
        egress: NetworkEgress,
        pool: DataPoolKind,
        config: NetworkGatewayConfig,
        effectiveApiHostCap: Int,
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

        val slots = hostCounts[egress.host]
        val apiUi = slots?.apiUi ?: 0
        val apiNonUi = slots?.apiNonUi ?: 0
        val media = slots?.media ?: 0
        val downloads = slots?.downloads ?: 0
        GatewayPoolLedger
            .checkHostAdmission(
                host = egress.host,
                pool = pool,
                effectiveHostCap = effectiveApiHostCap,
                hostUiActive = apiUi,
                hostNonUiActive = apiNonUi - downloads,
                hostDownloadsActive = downloads,
            )?.let { return BlockedBucket(it.bucketId, it.active, it.cap) }

        val totalHostCap = config.hostOverrides[egress.host] ?: maxOf(effectiveApiHostCap, config.mediaHostMaxConcurrent)
        val total = apiUi + apiNonUi + media
        if (total >= totalHostCap) {
            return BlockedBucket("host:${egress.host}", total, totalHostCap)
        }

        val sourceActive = sourceKeyCounts[egress.sourceKey] ?: 0
        if (sourceActive >= effectiveSourceCap) {
            return BlockedBucket("source:${egress.sourceKey}", sourceActive, effectiveSourceCap)
        }

        val groupCap = config.credentialGroupCap(egress.credentialGroup)
        val groupActive = credentialGroupCounts[egress.credentialGroup] ?: 0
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
                val active = trafficClassCounts[egress.trafficClass.ordinal]
                if (active >= cap) BlockedBucket("traffic:${egress.trafficClass.name}", active, cap) else null
            }
        val sourceBlocked =
            config.sourceOverrides[egress.source]?.let { cap ->
                val active = sourceCounts[egress.source.ordinal]
                if (active >= cap) BlockedBucket("source:${egress.source.name}", active, cap) else null
            }
        return trafficBlocked ?: sourceBlocked
    }

    fun checkRequestWindowDeferUntil(
        windowKey: String,
        nowMs: Long,
        requestsPerWindow: Int,
        requestWindowMs: Long,
    ): Long? {
        val bucket = requestWindows[windowKey] ?: return null
        bucket.windowMs = requestWindowMs
        pruneWindow(bucket.timestamps, nowMs, requestWindowMs)
        return if (bucket.timestamps.size >= requestsPerWindow) {
            bucket.timestamps[bucket.timestamps.size - requestsPerWindow] + requestWindowMs
        } else {
            null
        }
    }

    fun pruneExpiredWindows(nowMs: Long): Boolean {
        if (requestWindows.isEmpty()) return false
        var freedAny = false
        val iterator = requestWindows.entries.iterator()
        while (iterator.hasNext()) {
            val bucket = iterator.next().value
            if (pruneWindow(bucket.timestamps, nowMs, bucket.windowMs)) {
                freedAny = true
            }
            if (bucket.timestamps.isEmpty()) {
                iterator.remove()
            }
        }
        return freedAny
    }

    @Suppress("ReturnCount", "LongParameterList")
    fun tryAdmitMediaLease(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        config: NetworkGatewayConfig,
        effectiveApiHostCap: Int,
        channelGateHasEntry: Boolean,
        nowMs: Long,
        holderJob: Job?,
    ): NetworkGateway.Admission {
        val useStaticMux = isStaticMediaMuxCandidate(egress, config, channelGateHasEntry)
        val blocked =
            if (useStaticMux) {
                checkStaticMediaCapacity(egress, config)
            } else {
                checkMediaCapacity(egress, config, effectiveApiHostCap, channelGateHasEntry)
            }
        if (blocked != null) {
            return NetworkGateway.Admission.WaitSignal(blocked.wireName, "${blocked.wireName}:${blocked.active}/${blocked.cap}")
        }
        val lease =
            if (useStaticMux) {
                commitStaticMediaLease(
                    egress = egress,
                    context = context,
                    holderJob = holderJob,
                    onLeak = onLeak,
                )
            } else {
                commitDataLease(
                    egress = egress,
                    pool = DataPoolKind.MediaProbe,
                    context = context,
                    windowKey = null,
                    requestWindowMs = config.requestWindowMs,
                    nowMs = nowMs,
                    holderJob = holderJob,
                    onLeak = onLeak,
                )
            }
        return NetworkGateway.Admission.Grant(lease)
    }

    private fun commitStaticMediaLease(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        holderJob: Job?,
        onLeak: (Long) -> Unit,
    ): NetworkGateway.Lease {
        activeStaticMediaTotal += 1
        val slots = hostCounts.getOrPut(egress.host) { HostSlots() }
        slots.media += 1
        trafficClassCounts[egress.trafficClass.ordinal] += 1
        sourceCounts[egress.source.ordinal] += 1
        val nextSourceKey = (sourceKeyCounts[egress.sourceKey] ?: 0) + 1
        sourceKeyCounts[egress.sourceKey] = nextSourceKey
        sourceKeyActiveSnapshot.value = sourceKeyActiveSnapshot.value + (egress.sourceKey to nextSourceKey)
        return registerLease(
            egress = egress,
            context = context,
            isControlPool = false,
            pool = DataPoolKind.MediaProbe,
            holderJob = holderJob,
            onLeak = onLeak,
            isStaticMediaMux = true,
        )
    }

    @Suppress("ReturnCount", "LongParameterList")
    fun tryAdmitBusinessLease(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        pool: DataPoolKind,
        config: NetworkGatewayConfig,
        dynamicProfile: DynamicSourceProfile?,
        effectiveHostCap: Int,
        isAuthFrozen: Boolean,
        nowMs: Long,
        holderJob: Job?,
    ): NetworkGateway.Admission {
        val windowKey = dynamicProfile?.sourceKey ?: egress.credentialGroup
        val requestsPerWindow = dynamicProfile?.requestsPerWindow ?: config.requestsPerWindowFor(egress.source)
        val requestWindowMs = dynamicProfile?.requestWindowMs ?: config.requestWindowMs
        checkRequestWindowDeferUntil(windowKey, nowMs, requestsPerWindow, requestWindowMs)?.let { deferAtMs ->
            return NetworkGateway.Admission.DeferUntil(monotonicAtMs = deferAtMs, reason = "requestWindow")
        }
        if (isAuthFrozen) {
            return NetworkGateway.Admission.WaitSignal(
                DefaultNetworkGateway.AUTH_FREEZE_BUCKET_ID,
                DefaultNetworkGateway.AUTH_FREEZE_BUCKET_ID,
            )
        }
        val effectiveSourceCap = minOf(dynamicProfile?.maxConcurrent ?: config.sourceKeyCap(egress.sourceKey), effectiveHostCap)
        val blocked = checkDataCapacity(egress, pool, config, effectiveHostCap, effectiveSourceCap)
        if (blocked != null) {
            return NetworkGateway.Admission.WaitSignal(blocked.wireName, "${blocked.wireName}:${blocked.active}/${blocked.cap}")
        }
        val lease =
            commitDataLease(
                egress = egress,
                pool = pool,
                context = context,
                windowKey = windowKey,
                requestWindowMs = requestWindowMs,
                nowMs = nowMs,
                holderJob = holderJob,
                onLeak = onLeak,
            )
        return NetworkGateway.Admission.Grant(lease)
    }

    // Infallible commit point invoked only after all read-only admission checks succeed.
    @Suppress("LongParameterList")
    fun commitDataLease(
        egress: NetworkEgress,
        pool: DataPoolKind,
        context: NetworkAttemptContext,
        windowKey: String?,
        requestWindowMs: Long,
        nowMs: Long,
        holderJob: Job?,
        onLeak: (Long) -> Unit,
    ): NetworkGateway.Lease {
        poolActiveCounts[pool.ordinal] += 1
        activeDataTotal += 1
        val slots = hostCounts.getOrPut(egress.host) { HostSlots() }
        when (pool) {
            DataPoolKind.InteractiveUi -> {
                slots.apiUi += 1
                refreshForegroundSnapshot()
            }

            DataPoolKind.MediaProbe -> {
                slots.media += 1
            }

            DataPoolKind.BulkTransfer, DataPoolKind.BatchScan -> {
                slots.apiNonUi += 1
                if (pool == DataPoolKind.BulkTransfer) slots.downloads += 1
            }
        }
        trafficClassCounts[egress.trafficClass.ordinal] += 1
        sourceCounts[egress.source.ordinal] += 1
        val nextSourceKey = (sourceKeyCounts[egress.sourceKey] ?: 0) + 1
        sourceKeyCounts[egress.sourceKey] = nextSourceKey
        sourceKeyActiveSnapshot.value = sourceKeyActiveSnapshot.value + (egress.sourceKey to nextSourceKey)
        if (pool != DataPoolKind.MediaProbe) {
            credentialGroupCounts[egress.credentialGroup] = (credentialGroupCounts[egress.credentialGroup] ?: 0) + 1
            if (windowKey != null) {
                val bucket = requestWindows.getOrPut(windowKey) { WindowBucket(ArrayDeque(), requestWindowMs) }
                bucket.windowMs = requestWindowMs
                bucket.timestamps.addLast(nowMs)
            }
        }
        return registerLease(
            egress = egress,
            context = context,
            isControlPool = false,
            pool = pool,
            holderJob = holderJob,
            onLeak = onLeak,
        )
    }

    fun releaseLease(
        leaseId: Long,
        disposeHandle: Boolean,
    ): LeaseRecord? {
        val record = activeLeases.remove(leaseId) ?: return null
        if (disposeHandle) record.completionHandle?.dispose()
        if (record.isControlPool) {
            activeControlCount = (activeControlCount - 1).coerceAtLeast(0)
            refreshForegroundSnapshot()
        } else if (record.isStaticMediaMux) {
            activeStaticMediaTotal = (activeStaticMediaTotal - 1).coerceAtLeast(0)
            decrementHostSlot(record.host, DataPoolKind.MediaProbe)
            trafficClassCounts[record.trafficClass.ordinal] =
                (trafficClassCounts[record.trafficClass.ordinal] - 1).coerceAtLeast(0)
            sourceCounts[record.source.ordinal] = (sourceCounts[record.source.ordinal] - 1).coerceAtLeast(0)
            decrementSourceKey(record.sourceKey)
        } else {
            val pool = record.pool
            if (pool != null) {
                poolActiveCounts[pool.ordinal] = (poolActiveCounts[pool.ordinal] - 1).coerceAtLeast(0)
                activeDataTotal = (activeDataTotal - 1).coerceAtLeast(0)
                decrementHostSlot(record.host, pool)
                if (pool != DataPoolKind.MediaProbe) {
                    decrementMap(credentialGroupCounts, record.credentialGroup)
                }
            }
            trafficClassCounts[record.trafficClass.ordinal] =
                (trafficClassCounts[record.trafficClass.ordinal] - 1).coerceAtLeast(0)
            sourceCounts[record.source.ordinal] = (sourceCounts[record.source.ordinal] - 1).coerceAtLeast(0)
            decrementSourceKey(record.sourceKey)
        }
        return record
    }

    fun reclaimZombieLease(leaseId: Long): LeaseRecord? {
        val record = activeLeases[leaseId] ?: return null
        record.isZombie = true
        return releaseLease(leaseId, disposeHandle = false)
    }

    private fun decrementHostSlot(
        host: String,
        pool: DataPoolKind,
    ) {
        val slots = hostCounts[host] ?: return
        when (pool) {
            DataPoolKind.InteractiveUi -> {
                slots.apiUi = (slots.apiUi - 1).coerceAtLeast(0)
                refreshForegroundSnapshot()
            }

            DataPoolKind.MediaProbe -> {
                slots.media = (slots.media - 1).coerceAtLeast(0)
            }

            DataPoolKind.BulkTransfer, DataPoolKind.BatchScan -> {
                slots.apiNonUi = (slots.apiNonUi - 1).coerceAtLeast(0)
                if (pool == DataPoolKind.BulkTransfer) slots.downloads = (slots.downloads - 1).coerceAtLeast(0)
            }
        }
        if (slots.isEmpty()) hostCounts.remove(host)
    }

    private fun decrementSourceKey(sourceKey: String) {
        val count = sourceKeyCounts[sourceKey] ?: return
        if (count <= 1) {
            sourceKeyCounts.remove(sourceKey)
            sourceKeyActiveSnapshot.value = sourceKeyActiveSnapshot.value - sourceKey
        } else {
            val next = count - 1
            sourceKeyCounts[sourceKey] = next
            sourceKeyActiveSnapshot.value = sourceKeyActiveSnapshot.value + (sourceKey to next)
        }
    }

    private fun decrementMap(
        map: MutableMap<String, Int>,
        key: String,
    ) {
        val count = map[key] ?: return
        if (count <= 1) map.remove(key) else map[key] = count - 1
    }

    @Suppress("LongParameterList")
    private fun registerLease(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        isControlPool: Boolean,
        pool: DataPoolKind?,
        holderJob: Job?,
        onLeak: (Long) -> Unit,
        isStaticMediaMux: Boolean = false,
    ): NetworkGateway.Lease {
        val leaseId = nextLeaseId++
        val record =
            LeaseRecord(
                id = leaseId,
                host = egress.host,
                sourceKey = egress.sourceKey,
                credentialGroup = egress.credentialGroup,
                source = egress.source,
                operationId = context.operationId,
                parentOperationId = context.parentOperationId,
                isControlPool = isControlPool,
                pool = pool,
                trafficClass = egress.trafficClass,
                isStaticMediaMux = isStaticMediaMux,
            )
        activeLeases[leaseId] = record
        // Hardware-bind lease cleanup to the holding coroutine Job so forgotten releases never leak slots.
        record.completionHandle = holderJob?.invokeOnCompletion { onLeak(leaseId) }
        return NetworkGateway.Lease(leaseId)
    }

    private fun pruneWindow(
        timestamps: ArrayDeque<Long>,
        nowMs: Long,
        windowMs: Long,
    ): Boolean {
        var removed = false
        while (true) {
            val first = timestamps.firstOrNull() ?: return removed
            if (nowMs - first < windowMs) return removed
            timestamps.removeFirst()
            removed = true
        }
    }

    private class HostSlots(
        var apiUi: Int = 0,
        var apiNonUi: Int = 0,
        var media: Int = 0,
        var downloads: Int = 0,
    ) {
        fun isEmpty(): Boolean = apiUi == 0 && apiNonUi == 0 && media == 0
    }

    private class WindowBucket(
        val timestamps: ArrayDeque<Long>,
        var windowMs: Long,
    )

    data class BlockedBucket(
        val wireName: String,
        val active: Int,
        val cap: Int,
    )

    @Suppress("LongParameterList")
    class LeaseRecord(
        val id: Long,
        val host: String,
        val sourceKey: String,
        val credentialGroup: String,
        val source: NetworkSource,
        val operationId: String,
        val parentOperationId: String?,
        val isControlPool: Boolean,
        val pool: DataPoolKind?,
        val trafficClass: NetworkTrafficClass,
        val isStaticMediaMux: Boolean = false,
        var isZombie: Boolean = false,
        var completionHandle: DisposableHandle? = null,
    )

    companion object {
        const val STATIC_MEDIA_POOL_BUCKET_ID = "pool:staticMedia"
        private const val STATIC_MEDIA_NARROW_GLOBAL_THRESHOLD = 4
        val STATIC_H2_MEDIA_CDN_HOSTS: Set<String> =
            setOf(
                "avatars.githubusercontent.com",
                "raw.githubusercontent.com",
                "user-images.githubusercontent.com",
                "private-user-images.githubusercontent.com",
                "camo.githubusercontent.com",
                "opengraph.githubassets.com",
                "cdn.simpleicons.org",
            )
    }
}
