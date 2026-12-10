package zed.rainxch.core.data.scheduling

import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.scheduling.TaskDemand
import kotlin.math.ceil

// Single-entry bounded candidate selector backing UpdateTasksImpl's pump.
// Enforces hard queue capacity + spare-watermark shedding and Least-Active-Source Fair Backfill.
internal class WindowExecutionGate<T>(
    private val capacityProvider: () -> Int,
    private val maxQueueCapacityProvider: () -> Int = { NetworkGatewayConfig.DEFAULT_MAX_QUEUE_CAPACITY },
    private val spareShedWatermarkProvider: () -> Double = { NetworkGatewayConfig.DEFAULT_SPARE_SHED_WATERMARK },
    private val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
) {
    constructor(capacity: Int) : this(capacityProvider = { capacity })

    enum class EnqueueResult {
        Enqueued,
        AlreadyPresent,
        ShedSpareAtWatermark,
        RejectedQueueFull,
    }

    private val queue = mutableListOf<Entry<T>>()
    private var activeCount = 0
    private var nextSequence = 0L
    private var peakQueued = 0

    val active: Int get() = activeCount
    val pendingSize: Int get() = queue.size
    val peakQueuedCount: Int get() = peakQueued

    @Suppress("ReturnCount")
    fun enqueue(
        item: T,
        demandProvider: () -> TaskDemand,
        sourceKeyProvider: () -> String? = { null },
        readyAtMonotonicMs: Long? = null,
        blockedSignalEpoch: Long? = null,
    ): EnqueueResult {
        if (queue.any { it.item === item }) return EnqueueResult.AlreadyPresent
        val hardCap = maxQueueCapacityProvider().coerceAtLeast(1)
        val watermark = spareShedWatermarkProvider().coerceIn(MIN_WATERMARK, MAX_WATERMARK)
        val spareThreshold = ceil(hardCap * watermark).toInt().coerceAtLeast(1)
        val demand = demandProvider()
        if (demand == TaskDemand.SpareCapacityOnly && queue.size >= spareThreshold) {
            NetworkGatewayDiagnostics.reportFallback(
                reporter = reporter,
                fallbackKind = "QueueWatermarkShed",
                severity = DiagnosticSeverity.WARN,
                outcome = "shed",
                stage = "window-queue",
                extraData =
                    mapOf(
                        "queued" to queue.size.toString(),
                        "threshold" to spareThreshold.toString(),
                        "hardCap" to hardCap.toString(),
                    ),
            )
            return EnqueueResult.ShedSpareAtWatermark
        }
        if (queue.size >= hardCap) {
            NetworkGatewayDiagnostics.reportFallback(
                reporter = reporter,
                fallbackKind = "QueueCapacitySaturated",
                severity = DiagnosticSeverity.ERROR,
                outcome = "rejected",
                stage = "window-queue",
                extraData =
                    mapOf(
                        "queued" to queue.size.toString(),
                        "hardCap" to hardCap.toString(),
                    ),
            )
            return EnqueueResult.RejectedQueueFull
        }
        queue.add(
            Entry(
                item = item,
                sequence = nextSequence++,
                demandProvider = demandProvider,
                sourceKeyProvider = sourceKeyProvider,
                readyAtMonotonicMs = readyAtMonotonicMs,
                blockedSignalEpoch = blockedSignalEpoch,
            ),
        )
        if (queue.size > peakQueued) peakQueued = queue.size
        return EnqueueResult.Enqueued
    }

    fun remove(item: T): Boolean = queue.removeAll { it.item === item }

    fun clearBlockedEpoch() {
        for (entry in queue) {
            entry.blockedSignalEpoch = null
        }
    }

    fun markTimeReady(item: T) {
        queue.firstOrNull { it.item === item }?.readyAtMonotonicMs = null
    }

    fun pollNextReady(
        nowMonotonicMs: Long,
        currentSignalEpoch: Long,
        activeCountForSource: (String) -> Int = { 0 },
        effectiveCapForSource: (String) -> Int = { Int.MAX_VALUE },
    ): T? {
        val currentCap = capacityProvider().coerceAtLeast(1)
        val chosen =
            if (activeCount >= currentCap || queue.isEmpty()) {
                null
            } else {
                val readyEntries =
                    queue.filter { entry ->
                        val timeReady = entry.readyAtMonotonicMs == null || nowMonotonicMs >= entry.readyAtMonotonicMs!!
                        val signalReady = entry.blockedSignalEpoch == null || entry.blockedSignalEpoch!! < currentSignalEpoch
                        timeReady && signalReady
                    }
                SourceConcurrencyPolicy.selectFairCandidate(
                    candidates = readyEntries,
                    demandOf = { it.demandProvider() },
                    sourceKeyOf = { it.sourceKeyProvider() },
                    sequenceOf = { it.sequence },
                    capacity =
                        SourceConcurrencyPolicy.SourceCapacityLookup(
                            activeCountOf = activeCountForSource,
                            effectiveCapOf = effectiveCapForSource,
                        ),
                )
            }
        return chosen
            ?.also {
                queue.remove(it)
                activeCount += 1
            }?.item
    }

    fun firstStalledCandidate(nowMonotonicMs: Long): T? {
        if (activeCount > 0 || queue.isEmpty()) return null
        return queue
            .firstOrNull { entry ->
                entry.readyAtMonotonicMs == null || nowMonotonicMs >= entry.readyAtMonotonicMs!!
            }?.item
    }

    fun releaseActive() {
        activeCount = maxOf(0, activeCount - 1)
    }

    private class Entry<T>(
        val item: T,
        val sequence: Long,
        val demandProvider: () -> TaskDemand,
        val sourceKeyProvider: () -> String?,
        var readyAtMonotonicMs: Long?,
        var blockedSignalEpoch: Long?,
    )

    private companion object {
        const val MIN_WATERMARK = 0.1
        const val MAX_WATERMARK = 1.0
    }
}
