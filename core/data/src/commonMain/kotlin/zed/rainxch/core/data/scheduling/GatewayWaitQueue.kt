package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import kotlin.math.ceil

@Suppress("LongParameterList")
internal class WaiterNode(
    val egress: NetworkEgress,
    val context: NetworkAttemptContext,
    val isMedia: Boolean,
    val sequence: Long,
    val enqueuedAtMonotonicMs: Long,
    var readyAtMonotonicMs: Long?,
    val waitReason: TaskWaitReason,
    val limitMs: Long,
    val waitStartedAtMs: Long,
    var frozenWaitMs: Long = 0L,
    var frozenSinceMs: Long? = null,
) {
    val deferred = CompletableDeferred<Unit>()
    var refusal: NetworkGateway.Admission? = null
}

internal sealed interface WaitAdmission {
    data object WakeNow : WaitAdmission

    data object Skip : WaitAdmission

    data class Grantable(
        val controlPool: Boolean,
        val priority: Int,
    ) : WaitAdmission

    data class Defer(
        val readyAtMs: Long,
    ) : WaitAdmission
}

private sealed interface EnqueueOutcome {
    data class Enqueued(
        val node: WaiterNode,
    ) : EnqueueOutcome

    data class Refused(
        val admission: NetworkGateway.Admission,
    ) : EnqueueOutcome
}

// Owns the gateway's suspended waiters, wake selection, and timer-driven wakeups. Every method
// marked Locked must be called while the gateway and queue share the same mutex.
@Suppress("TooManyFunctions", "LongParameterList")
internal class GatewayWaitQueue(
    private val mutex: Mutex,
    private val scope: CoroutineScope?,
    private val delayFn: suspend (Long) -> Unit,
    private val monotonicClock: MonotonicClock,
    private val reporter: DiagnosticReporter,
    private val configProvider: () -> NetworkGatewayConfig,
    private val sourceActiveCount: (String) -> Int,
    private val isAuthFreezeBlocking: (NetworkEgress) -> Boolean,
    private val classify: (WaiterNode) -> WaitAdmission,
    private val admit: (NetworkEgress, NetworkAttemptContext, Job?) -> NetworkGateway.Admission,
    private val releaseLease: suspend (NetworkGateway.Lease) -> Unit,
    private val syncFences: () -> Unit,
    private val afterTimerLocked: () -> Unit,
) {
    private val businessWaiters = mutableListOf<WaiterNode>()
    private val mediaWaiters = ArrayDeque<WaiterNode>()
    private var nextWaiterSequence = 1L
    private var waiterTimerJob: Job? = null
    private var waiterTimerAtMs: Long? = null
    private var waiterTimeoutJob: Job? = null
    private var waiterTimeoutAtMs: Long? = null

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount", "ThrowsCount", "TooGenericExceptionCaught")
    suspend fun awaitLease(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        onWait: (TaskWaitReason) -> Unit,
        onGranted: () -> Unit,
        holderJobOverride: Job? = null,
    ): NetworkGateway.LeaseOutcome<NetworkGateway.Lease> {
        val holderJob = holderJobOverride ?: currentCoroutineContext()[Job]
        var waitStartedAtMs: Long? = null
        var frozenWaitMs = 0L
        var priorSequence: Long? = null
        var priorEnqueuedAtMs: Long? = null
        var wasWoken = false
        while (true) {
            try {
                currentCoroutineContext().ensureActive()
            } catch (failure: CancellationException) {
                passBatonIfWoken(wasWoken)
                throw failure
            }
            var waiter: WaiterNode? = null
            var waitReason: TaskWaitReason? = null
            val decision =
                try {
                    mutex.withLock {
                        val admission = admit(egress, context, holderJob)
                        when (admission) {
                            is NetworkGateway.Admission.Grant -> {
                                wakeNextWaitersLocked()
                                admission
                            }

                            is NetworkGateway.Admission.FailFast,
                            is NetworkGateway.Admission.SwitchHop,
                            -> {
                                admission
                            }

                            is NetworkGateway.Admission.WaitSignal -> {
                                val reason =
                                    if (admission.bucketId == DefaultNetworkGateway.AUTH_FREEZE_BUCKET_ID) {
                                        TaskWaitReason.WaitingCooldown
                                    } else {
                                        TaskWaitReason.WaitingSlot
                                    }
                                when (
                                    val outcome =
                                        enqueueWaiterLocked(
                                            egress = egress,
                                            context = context,
                                            waitReason = reason,
                                            readyAtMonotonicMs = null,
                                            nowMs = monotonicClock.nowMs(),
                                            priorWaitStartedAtMs = waitStartedAtMs,
                                            priorFrozenWaitMs = frozenWaitMs,
                                            priorSequence = priorSequence,
                                            priorEnqueuedAtMs = priorEnqueuedAtMs,
                                        )
                                ) {
                                    is EnqueueOutcome.Enqueued -> {
                                        waiter = outcome.node
                                        waitReason = reason
                                        admission
                                    }

                                    is EnqueueOutcome.Refused -> {
                                        outcome.admission
                                    }
                                }
                            }

                            is NetworkGateway.Admission.DeferUntil -> {
                                val reason = TaskWaitReason.WaitingCooldown
                                when (
                                    val outcome =
                                        enqueueWaiterLocked(
                                            egress = egress,
                                            context = context,
                                            waitReason = reason,
                                            readyAtMonotonicMs = admission.monotonicAtMs,
                                            nowMs = monotonicClock.nowMs(),
                                            priorWaitStartedAtMs = waitStartedAtMs,
                                            priorFrozenWaitMs = frozenWaitMs,
                                            priorSequence = priorSequence,
                                            priorEnqueuedAtMs = priorEnqueuedAtMs,
                                        )
                                ) {
                                    is EnqueueOutcome.Enqueued -> {
                                        waiter = outcome.node
                                        waitReason = reason
                                        admission
                                    }

                                    is EnqueueOutcome.Refused -> {
                                        outcome.admission
                                    }
                                }
                            }
                        }
                    }
                } catch (failure: CancellationException) {
                    // Cancelled while re-acquiring the mutex after a wake: hand the wake baton on.
                    passBatonIfWoken(wasWoken)
                    throw failure
                }
            try {
                currentCoroutineContext().ensureActive()
            } catch (failure: CancellationException) {
                if (decision is NetworkGateway.Admission.Grant) {
                    releaseLease(decision.lease)
                }
                withContext(NonCancellable) {
                    mutex.withLock {
                        waiter?.let { removeWaiterLocked(it) }
                        if (wasWoken || waiter?.deferred?.isCompleted == true) {
                            wakeNextWaitersLocked(waiter)
                        }
                    }
                }
                throw failure
            }
            if (decision is NetworkGateway.Admission.Grant) {
                try {
                    onGranted()
                } catch (failure: Throwable) {
                    releaseLease(decision.lease)
                    throw failure
                }
                return NetworkGateway.LeaseOutcome.Executed(decision.lease)
            }
            if (decision is NetworkGateway.Admission.FailFast || decision is NetworkGateway.Admission.SwitchHop) {
                passBatonIfWoken(wasWoken)
                return NetworkGateway.LeaseOutcome.Refused(decision)
            }
            if (wasWoken) {
                passBatonIfWoken(wasWoken = true, exclude = waiter)
                wasWoken = false
            }
            val node =
                waiter
                    ?: run {
                        passBatonIfWoken(wasWoken)
                        return NetworkGateway.LeaseOutcome.Refused(decision)
                    }
            waitStartedAtMs = node.waitStartedAtMs
            frozenWaitMs = node.frozenWaitMs
            priorSequence = node.sequence
            priorEnqueuedAtMs = node.enqueuedAtMonotonicMs
            try {
                waitReason?.let(onWait)
                node.deferred.await()
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    mutex.withLock {
                        removeWaiterLocked(node)
                        wakeNextWaitersLocked()
                    }
                }
                throw failure
            }
            wasWoken = true
            node.refusal?.let { refusal ->
                node.refusal = null
                passBatonIfWoken(wasWoken = true)
                return NetworkGateway.LeaseOutcome.Refused(refusal)
            }
        }
    }

    private suspend fun passBatonIfWoken(
        wasWoken: Boolean,
        exclude: WaiterNode? = null,
    ) {
        if (!wasWoken) return
        withContext(NonCancellable) {
            mutex.withLock {
                wakeNextWaitersLocked(exclude)
            }
        }
    }

    @Suppress("LongMethod", "ReturnCount")
    private fun enqueueWaiterLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        waitReason: TaskWaitReason,
        readyAtMonotonicMs: Long?,
        nowMs: Long,
        priorWaitStartedAtMs: Long? = null,
        priorFrozenWaitMs: Long = 0L,
        priorSequence: Long? = null,
        priorEnqueuedAtMs: Long? = null,
    ): EnqueueOutcome {
        val isMedia = egress.trafficClass == NetworkTrafficClass.MediaProbe
        val demand = context.effectiveDemand()
        if (isMedia) {
            if (mediaWaiters.size >= MAX_MEDIA_QUEUE) {
                val oldest = mediaWaiters.removeFirst()
                oldest.refusal =
                    NetworkGateway.Admission.FailFast(
                        code = FailureCode.ResourceStuck,
                        reason = "mediaQueueDropOldest",
                    )
                NetworkGatewayDiagnostics.reportFallback(
                    reporter = reporter,
                    fallbackKind = "MediaQueueDropOldest",
                    severity = DiagnosticSeverity.WARN,
                    outcome = "dropped",
                    host = oldest.egress.host,
                    operationId = oldest.context.operationId,
                    parentOperationId = oldest.context.parentOperationId,
                    stage = "media-queue",
                    extraData =
                        mapOf(
                            "queued" to mediaWaiters.size.toString(),
                            "maxMediaQueue" to MAX_MEDIA_QUEUE.toString(),
                            "droppedOperationId" to oldest.context.operationId,
                        ),
                )
                oldest.deferred.complete(Unit)
            }
        } else {
            val config = configProvider()
            val hardCap = config.maxQueueCapacity.coerceAtLeast(1)
            val watermark =
                config.spareShedWatermark.coerceIn(MIN_SPARE_SHED_WATERMARK, MAX_SPARE_SHED_WATERMARK)
            val spareThreshold = ceil(hardCap * watermark).toInt().coerceAtLeast(1)
            if (demand == TaskDemand.SpareCapacityOnly && businessWaiters.size >= spareThreshold) {
                NetworkGatewayDiagnostics.reportFallback(
                    reporter = reporter,
                    fallbackKind = "QueueWatermarkShed",
                    severity = DiagnosticSeverity.WARN,
                    outcome = "shed",
                    host = egress.host,
                    operationId = context.operationId,
                    parentOperationId = context.parentOperationId,
                    stage = "network-queue",
                    extraData =
                        mapOf(
                            "queued" to businessWaiters.size.toString(),
                            "threshold" to spareThreshold.toString(),
                            "hardCap" to hardCap.toString(),
                        ),
                )
                return EnqueueOutcome.Refused(
                    NetworkGateway.Admission.FailFast(
                        code = FailureCode.ResourceStuck,
                        reason = "queueWatermarkShed",
                    ),
                )
            }
            if (businessWaiters.size >= hardCap) {
                NetworkGatewayDiagnostics.reportFallback(
                    reporter = reporter,
                    fallbackKind = "QueueCapacitySaturated",
                    severity = DiagnosticSeverity.ERROR,
                    outcome = "rejected",
                    host = egress.host,
                    operationId = context.operationId,
                    parentOperationId = context.parentOperationId,
                    stage = "network-queue",
                    extraData =
                        mapOf(
                            "queued" to businessWaiters.size.toString(),
                            "hardCap" to hardCap.toString(),
                        ),
                )
                return EnqueueOutcome.Refused(
                    NetworkGateway.Admission.FailFast(
                        code = FailureCode.ResourceStuck,
                        reason = "queueCapacitySaturated",
                    ),
                )
            }
        }
        val node =
            WaiterNode(
                egress = egress,
                context = context,
                isMedia = isMedia,
                sequence = priorSequence ?: nextWaiterSequence++,
                enqueuedAtMonotonicMs = priorEnqueuedAtMs ?: nowMs,
                readyAtMonotonicMs = readyAtMonotonicMs,
                waitReason = waitReason,
                limitMs = if (isMedia) MEDIA_QUEUE_WAIT_TIMEOUT_MS else BUSINESS_QUEUE_WAIT_TIMEOUT_MS,
                waitStartedAtMs = priorWaitStartedAtMs ?: nowMs,
                frozenWaitMs = priorFrozenWaitMs,
                frozenSinceMs = if (isAuthFreezeBlocking(egress)) nowMs else null,
            )
        if (isMedia) {
            mediaWaiters.addLast(node)
        } else {
            businessWaiters.add(node)
        }
        if (readyAtMonotonicMs != null) scheduleWaiterTimerLocked(nowMs)
        refreshWaiterTimeoutsLocked(nowMs)
        return EnqueueOutcome.Enqueued(node)
    }

    private fun removeWaiterLocked(node: WaiterNode) {
        if (node.isMedia) {
            mediaWaiters.remove(node)
        } else {
            businessWaiters.remove(node)
        }
        if (waiterTimerAtMs != null) scheduleWaiterTimerLocked(monotonicClock.nowMs())
        scheduleWaiterTimeoutLocked(monotonicClock.nowMs())
    }

    fun clearDeferredReadinessLocked() {
        businessWaiters.forEach { it.readyAtMonotonicMs = null }
        mediaWaiters.forEach { it.readyAtMonotonicMs = null }
    }

    fun pendingWaiterCount(): Int = businessWaiters.size + mediaWaiters.size

    fun wakeNextWaitersLocked(exclude: WaiterNode? = null) {
        val nowMs = monotonicClock.nowMs()
        refreshWaiterTimeoutsLocked(nowMs)
        wakeMediaLocked(nowMs, exclude)
        wakeBusinessLocked(nowMs, exclude)
        scheduleWaiterTimerLocked(nowMs)
        scheduleWaiterTimeoutLocked(nowMs)
    }

    @Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements")
    private fun wakeMediaLocked(
        nowMs: Long,
        exclude: WaiterNode?,
    ) {
        val wakeNow = mutableListOf<WaiterNode>()
        var bestGrantable: WaiterNode? = null
        for (node in mediaWaiters) {
            if (node === exclude) continue
            if (!isReady(node, nowMs)) continue
            when (val admission = classify(node)) {
                WaitAdmission.WakeNow -> {
                    wakeNow += node
                }

                is WaitAdmission.Defer -> {
                    node.readyAtMonotonicMs = maxOf(node.readyAtMonotonicMs ?: admission.readyAtMs, admission.readyAtMs)
                }

                is WaitAdmission.Grantable -> {
                    if (bestGrantable == null || node.sequence > bestGrantable.sequence) {
                        bestGrantable = node
                    }
                }

                WaitAdmission.Skip -> {}
            }
        }
        wakeNow.forEach { node ->
            mediaWaiters.remove(node)
            node.deferred.complete(Unit)
        }
        bestGrantable?.let { node ->
            mediaWaiters.remove(node)
            node.deferred.complete(Unit)
        }
    }

    @Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements")
    private fun wakeBusinessLocked(
        nowMs: Long,
        exclude: WaiterNode?,
    ) {
        val wakeNow = mutableListOf<WaiterNode>()
        val controlCandidates = mutableListOf<Pair<WaiterNode, WaitAdmission.Grantable>>()
        val dataCandidates = mutableListOf<WaiterNode>()
        for (node in businessWaiters) {
            if (node === exclude) continue
            if (!isReady(node, nowMs)) continue
            when (val admission = classify(node)) {
                WaitAdmission.WakeNow -> {
                    wakeNow += node
                }

                is WaitAdmission.Defer -> {
                    node.readyAtMonotonicMs = maxOf(node.readyAtMonotonicMs ?: admission.readyAtMs, admission.readyAtMs)
                }

                is WaitAdmission.Grantable -> {
                    if (admission.controlPool) {
                        controlCandidates += node to admission
                    } else {
                        dataCandidates += node
                    }
                }

                WaitAdmission.Skip -> {}
            }
        }
        wakeNow.forEach { node ->
            businessWaiters.remove(node)
            node.deferred.complete(Unit)
        }

        val bestControl =
            controlCandidates
                .maxByOrNull { it.second.priority }
                ?.let { best ->
                    controlCandidates
                        .filter { it.second.priority == best.second.priority }
                        .minByOrNull { it.first.sequence }
                }?.first
        bestControl?.let { node ->
            businessWaiters.remove(node)
            node.deferred.complete(Unit)
        }

        val bestData =
            SourceConcurrencyPolicy.selectFairCandidate(
                candidates = dataCandidates,
                demandOf = { node -> agedDemand(node, nowMs) },
                sourceKeyOf = { node -> node.egress.sourceKey.takeIf { it.isNotBlank() } ?: node.egress.host },
                sequenceOf = { node -> node.sequence },
                capacity =
                    SourceConcurrencyPolicy.SourceCapacityLookup(
                        activeCountOf = sourceActiveCount,
                        effectiveCapOf = { Int.MAX_VALUE },
                    ),
            )
        bestData?.let { node ->
            businessWaiters.remove(node)
            node.deferred.complete(Unit)
        }
    }

    private fun agedDemand(
        node: WaiterNode,
        nowMs: Long,
    ): TaskDemand {
        val demand = node.context.effectiveDemand()
        val frozen = isAuthFreezeBlocking(node.egress)
        val waitedMs = (nowMs - node.enqueuedAtMonotonicMs).coerceAtLeast(0L)
        if (frozen || waitedMs < AGING_THRESHOLD_MS) return demand
        return when (demand) {
            TaskDemand.SpareCapacityOnly -> TaskDemand.NormalProgress
            TaskDemand.NormalProgress -> TaskDemand.ForegroundNeeded
            TaskDemand.ForegroundNeeded -> TaskDemand.ForegroundNeeded
        }
    }

    private fun isReady(
        node: WaiterNode,
        nowMs: Long,
    ): Boolean = node.readyAtMonotonicMs?.let { nowMs >= it } ?: true

    @Suppress("ReturnCount")
    private fun scheduleWaiterTimerLocked(nowMs: Long) {
        val target =
            (businessWaiters.asSequence() + mediaWaiters.asSequence())
                .mapNotNull { it.readyAtMonotonicMs }
                .minOrNull()
        if (target == null || target <= nowMs) {
            waiterTimerJob?.cancel()
            waiterTimerJob = null
            waiterTimerAtMs = null
            return
        }
        val targetScope = scope ?: return
        if (waiterTimerJob?.isActive == true && waiterTimerAtMs == target) return
        waiterTimerJob?.cancel()
        waiterTimerAtMs = target
        waiterTimerJob =
            targetScope.launch {
                delayFn((target - nowMs).coerceAtLeast(1L))
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (waiterTimerAtMs == target) {
                            waiterTimerAtMs = null
                            waiterTimerJob = null
                            syncFences()
                            wakeNextWaitersLocked()
                            afterTimerLocked()
                        }
                    }
                }
            }
    }

    @Suppress("ReturnCount")
    private fun refreshWaiterTimeoutsLocked(nowMs: Long) {
        val snapshot = businessWaiters.toList() + mediaWaiters.toList()
        for (node in snapshot) {
            if (isAuthFreezeBlocking(node.egress)) {
                if (node.frozenSinceMs == null) node.frozenSinceMs = nowMs
                continue
            }
            node.frozenSinceMs?.let { startedAt ->
                node.frozenWaitMs += (nowMs - startedAt).coerceAtLeast(0L)
                node.frozenSinceMs = null
            }
            val deadline = node.waitStartedAtMs + node.limitMs + node.frozenWaitMs
            if (nowMs >= deadline) {
                removeWaiterLocked(node)
                node.refusal =
                    NetworkGateway.Admission.FailFast(
                        code = FailureCode.ResourceStuck,
                        reason = if (node.isMedia) "mediaQueueTimeout" else "queueWaitTimeout",
                    )
                node.deferred.complete(Unit)
            }
        }
    }

    @Suppress("ReturnCount")
    private fun scheduleWaiterTimeoutLocked(nowMs: Long) {
        val target =
            (businessWaiters.asSequence() + mediaWaiters.asSequence())
                .filter { it.frozenSinceMs == null }
                .map { it.waitStartedAtMs + it.limitMs + it.frozenWaitMs }
                .minOrNull()
        if (target == null || target <= nowMs) {
            waiterTimeoutJob?.cancel()
            waiterTimeoutJob = null
            waiterTimeoutAtMs = null
            return
        }
        val targetScope = scope ?: return
        if (waiterTimeoutJob?.isActive == true && waiterTimeoutAtMs == target) return
        waiterTimeoutJob?.cancel()
        waiterTimeoutAtMs = target
        waiterTimeoutJob =
            targetScope.launch {
                delayFn((target - nowMs).coerceAtLeast(1L))
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (waiterTimeoutAtMs == target) {
                            waiterTimeoutAtMs = null
                            waiterTimeoutJob = null
                            syncFences()
                            refreshWaiterTimeoutsLocked(monotonicClock.nowMs())
                            wakeNextWaitersLocked()
                            afterTimerLocked()
                        }
                    }
                }
            }
    }

    companion object {
        private const val MIN_SPARE_SHED_WATERMARK = 0.1
        private const val MAX_SPARE_SHED_WATERMARK = 1.0
        const val MAX_MEDIA_QUEUE = 24
        const val AGING_THRESHOLD_MS = 10_000L
        const val BUSINESS_QUEUE_WAIT_TIMEOUT_MS = 30_000L
        const val MEDIA_QUEUE_WAIT_TIMEOUT_MS = 5_000L
    }
}
