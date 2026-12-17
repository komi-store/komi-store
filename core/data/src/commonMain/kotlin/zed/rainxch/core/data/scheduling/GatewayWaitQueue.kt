package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import kotlin.math.ceil

@Suppress("LongParameterList")
internal class WaiterNode(
    val sequence: Long,
    val egress: NetworkEgress,
    val context: NetworkAttemptContext,
    val callerJob: Job?,
    val leaseHolderJob: Job?,
    val isControl: Boolean,
    val isMedia: Boolean,
    val enqueuedAtMs: Long,
    var readyAtMs: Long?,
    val limitMs: Long,
    var frozenWaitMs: Long = 0L,
    var frozenSinceMs: Long? = null,
) {
    val result = CompletableDeferred<NetworkGateway.LeaseOutcome<NetworkGateway.Lease>>()
}

private sealed interface EntryDecision {
    class Immediate(
        val outcome: NetworkGateway.LeaseOutcome<NetworkGateway.Lease>,
    ) : EntryDecision

    class Queued(
        val node: WaiterNode,
        val waitReason: TaskWaitReason,
    ) : EntryDecision
}

private sealed interface EnqueueOutcome {
    data class Enqueued(
        val node: WaiterNode,
    ) : EnqueueOutcome

    data class Refused(
        val admission: NetworkGateway.Admission,
    ) : EnqueueOutcome
}

// Direct In-Lock Lease Grant wait queue: waiters enqueue once and never requeue or pass batons;
// pumpLocked grants leases atomically under the shared gateway mutex and cleanupWaiter reclaims
// any lease granted in the cancellation or onWait-failure race window.
@Suppress("TooManyFunctions")
internal class GatewayWaitQueue(
    private val gateway: DefaultNetworkGateway,
) {
    private val businessWaiters = mutableListOf<WaiterNode>()
    private val mediaWaiters = ArrayDeque<WaiterNode>()
    private var nextWaiterSequence = 1L

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    suspend fun awaitLease(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        onWait: (TaskWaitReason) -> Unit,
        holderJobOverride: Job? = null,
    ): NetworkGateway.LeaseOutcome<NetworkGateway.Lease> {
        currentCoroutineContext().ensureActive()
        val callerJob = currentCoroutineContext()[Job]
        val leaseHolderJob = holderJobOverride ?: callerJob
        val decision = gateway.mutex.withLock { admitOrEnqueueLocked(egress, context, callerJob, leaseHolderJob) }
        return when (decision) {
            is EntryDecision.Immediate -> {
                if (!currentCoroutineContext().isActive) {
                    if (decision.outcome is NetworkGateway.LeaseOutcome.Executed) {
                        withContext(NonCancellable) { gateway.mutex.withLock { gateway.releaseActiveLeaseLocked(decision.outcome.value) } }
                    }
                    currentCoroutineContext().ensureActive()
                }
                decision.outcome
            }

            is EntryDecision.Queued -> {
                try {
                    onWait(decision.waitReason)
                    decision.node.result.await()
                } catch (t: Throwable) {
                    withContext(NonCancellable) { cleanupWaiter(decision.node) }
                    throw t
                }
            }
        }
    }

    private fun admitOrEnqueueLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        callerJob: Job?,
        leaseHolderJob: Job?,
    ): EntryDecision {
        val nowMs = gateway.syncBeforeEntryLocked()
        val decision =
            when (val admission = gateway.tryAdmitLocked(egress, context, leaseHolderJob, nowMs, true)) {
                is NetworkGateway.Admission.Grant -> {
                    EntryDecision.Immediate(NetworkGateway.LeaseOutcome.Executed(admission.lease))
                }

                is NetworkGateway.Admission.FailFast,
                is NetworkGateway.Admission.SwitchHop,
                -> {
                    EntryDecision.Immediate(NetworkGateway.LeaseOutcome.Refused(admission))
                }

                is NetworkGateway.Admission.WaitSignal -> {
                    val reason =
                        if (admission.bucketId == DefaultNetworkGateway.AUTH_FREEZE_BUCKET_ID) {
                            TaskWaitReason.WaitingCooldown
                        } else {
                            TaskWaitReason.WaitingSlot
                        }
                    enqueueAsDecisionLocked(egress, context, callerJob, leaseHolderJob, null, nowMs, reason)
                }

                is NetworkGateway.Admission.DeferUntil -> {
                    enqueueAsDecisionLocked(
                        egress,
                        context,
                        callerJob,
                        leaseHolderJob,
                        admission.monotonicAtMs,
                        nowMs,
                        TaskWaitReason.WaitingCooldown,
                    )
                }
            }
        gateway.rescheduleTimerLocked(nowMs)
        return decision
    }

    @Suppress("LongParameterList")
    private fun enqueueAsDecisionLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        callerJob: Job?,
        leaseHolderJob: Job?,
        readyAtMs: Long?,
        nowMs: Long,
        waitReason: TaskWaitReason,
    ): EntryDecision =
        when (val outcome = enqueueWaiterLocked(egress, context, callerJob, leaseHolderJob, readyAtMs, nowMs)) {
            is EnqueueOutcome.Enqueued -> EntryDecision.Queued(outcome.node, waitReason)
            is EnqueueOutcome.Refused -> EntryDecision.Immediate(NetworkGateway.LeaseOutcome.Refused(outcome.admission))
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun cleanupWaiter(node: WaiterNode) {
        gateway.mutex.withLock {
            removeWaiterLocked(node)
            if (node.result.isCompleted) {
                val outcome = node.result.getCompleted()
                if (outcome is NetworkGateway.LeaseOutcome.Executed) {
                    gateway.releaseActiveLeaseLocked(outcome.value)
                    return
                }
            }
            gateway.rescheduleTimerLocked(gateway.monotonicClock.nowMs())
        }
    }

    fun hasWaiters(): Boolean = businessWaiters.isNotEmpty() || mediaWaiters.isNotEmpty()

    fun pendingWaiterCount(): Int = businessWaiters.size + mediaWaiters.size

    fun hasDueDeferredWaiter(nowMs: Long): Boolean =
        businessWaiters.any { it.readyAtMs?.let { at -> at <= nowMs } == true } ||
            mediaWaiters.any { it.readyAtMs?.let { at -> at <= nowMs } == true }

    fun clearDeferredReadinessLocked() {
        businessWaiters.forEach { it.readyAtMs = null }
        mediaWaiters.forEach { it.readyAtMs = null }
    }

    fun earliestDeadlineAtMs(): Long? {
        var earliest: Long? = null

        fun consider(candidate: Long) {
            if (earliest == null || candidate < earliest!!) earliest = candidate
        }

        fun scan(nodes: Iterable<WaiterNode>) {
            for (node in nodes) {
                node.readyAtMs?.let(::consider)
                if (node.frozenSinceMs == null) {
                    consider(node.enqueuedAtMs + node.limitMs + node.frozenWaitMs)
                }
            }
        }
        scan(businessWaiters)
        scan(mediaWaiters)
        return earliest
    }

    fun pumpLocked(nowMs: Long) {
        sweepInactiveTimeoutAndTerminalLocked(businessWaiters, nowMs)
        sweepInactiveTimeoutAndTerminalLocked(mediaWaiters, nowMs)
        pumpControlLocked(nowMs)
        pumpMediaLocked(nowMs)
        pumpBusinessDataLocked(nowMs)
        gateway.rescheduleTimerLocked(nowMs)
    }

    private fun sweepInactiveTimeoutAndTerminalLocked(
        queue: MutableCollection<WaiterNode>,
        nowMs: Long,
    ) {
        val iterator = queue.iterator()
        while (iterator.hasNext()) {
            if (shouldRemoveDuringSweepLocked(iterator.next(), nowMs)) {
                iterator.remove()
            }
        }
    }

    @Suppress("ReturnCount")
    private fun shouldRemoveDuringSweepLocked(
        node: WaiterNode,
        nowMs: Long,
    ): Boolean {
        if (node.callerJob?.isActive == false || node.leaseHolderJob?.isActive == false) return true
        if (!node.isControl && !node.isMedia && gateway.cooldownAndFreeze.isAuthFrozenFor(node.egress)) {
            if (node.frozenSinceMs == null) node.frozenSinceMs = nowMs
            return false
        }
        node.frozenSinceMs?.let { startedAt ->
            node.frozenWaitMs += (nowMs - startedAt).coerceAtLeast(0L)
            node.frozenSinceMs = null
        }
        val deadline = node.enqueuedAtMs + node.limitMs + node.frozenWaitMs
        if (nowMs >= deadline) {
            completeWaiterTimeoutLocked(node)
            return true
        }
        return applySweepDecisionLocked(node, nowMs)
    }

    private fun applySweepDecisionLocked(
        node: WaiterNode,
        nowMs: Long,
    ): Boolean {
        val (decision, channelState) = gateway.checkWaiterSweepDecisionLocked(node.egress, node.context, nowMs) ?: return false
        return when (decision) {
            is NetworkGateway.Admission.FailFast,
            is NetworkGateway.Admission.SwitchHop,
            -> {
                val pool = if (node.isMedia) DataPoolKind.MediaProbe.wireName else "data"
                NetworkGatewayDiagnostics.reportGatewayAdmission(
                    gateway = gateway,
                    egress = node.egress,
                    context = node.context,
                    pool = pool,
                    decision = decision,
                    recordWaitEvent = true,
                    channelState = channelState,
                )
                node.result.complete(NetworkGateway.LeaseOutcome.Refused(decision))
                true
            }

            is NetworkGateway.Admission.DeferUntil -> {
                node.readyAtMs = maxOf(node.readyAtMs ?: decision.monotonicAtMs, decision.monotonicAtMs)
                false
            }

            else -> {
                false
            }
        }
    }

    private fun completeWaiterTimeoutLocked(node: WaiterNode) {
        val reason = if (node.isMedia) "mediaQueueTimeout" else "queueWaitTimeout"
        NetworkGatewayDiagnostics.reportQueueFallback(
            reporter = gateway.reporter,
            fallbackKind = if (node.isMedia) "MediaQueueTimeout" else "QueueWaitTimeout",
            severity = DiagnosticSeverity.WARN,
            outcome = "timedOut",
            egress = node.egress,
            context = node.context,
            stage = if (node.isMedia) "media-queue" else "network-queue",
            detailCode = reason,
        )
        node.result.complete(
            NetworkGateway.LeaseOutcome.Refused(
                NetworkGateway.Admission.FailFast(FailureCode.ResourceStuck, reason = reason),
            ),
        )
    }

    private fun pumpControlLocked(nowMs: Long) {
        val readyControl =
            businessWaiters
                .filter { it.isControl && isReady(it, nowMs) }
                .sortedWith(compareByDescending<WaiterNode> { it.context.effectiveDemand().priority }.thenBy { it.sequence })
        for (node in readyControl) {
            when (val verdict = gateway.tryAdmitLocked(node.egress, node.context, node.leaseHolderJob, nowMs, false)) {
                is NetworkGateway.Admission.Grant -> {
                    businessWaiters.remove(node)
                    node.result.complete(NetworkGateway.LeaseOutcome.Executed(verdict.lease))
                }

                is NetworkGateway.Admission.FailFast,
                is NetworkGateway.Admission.SwitchHop,
                -> {
                    businessWaiters.remove(node)
                    node.result.complete(NetworkGateway.LeaseOutcome.Refused(verdict))
                }

                is NetworkGateway.Admission.WaitSignal -> {
                    break
                }

                is NetworkGateway.Admission.DeferUntil -> {
                    node.readyAtMs = maxOf(node.readyAtMs ?: verdict.monotonicAtMs, verdict.monotonicAtMs)
                }
            }
        }
    }

    private fun pumpMediaLocked(nowMs: Long) {
        if (mediaWaiters.isEmpty()) return
        val skippedHosts = HashSet<String>()
        for (node in mediaWaiters.toList()) {
            if (!stepMediaNodeLocked(node, nowMs, skippedHosts)) break
        }
    }

    private fun stepMediaNodeLocked(
        node: WaiterNode,
        nowMs: Long,
        skippedHosts: MutableSet<String>,
    ): Boolean {
        if (!isReady(node, nowMs) || node.egress.host in skippedHosts) return true
        return when (val verdict = gateway.tryAdmitLocked(node.egress, node.context, node.leaseHolderJob, nowMs, false)) {
            is NetworkGateway.Admission.Grant -> {
                mediaWaiters.remove(node)
                node.result.complete(NetworkGateway.LeaseOutcome.Executed(verdict.lease))
                true
            }

            is NetworkGateway.Admission.FailFast,
            is NetworkGateway.Admission.SwitchHop,
            -> {
                mediaWaiters.remove(node)
                node.result.complete(NetworkGateway.LeaseOutcome.Refused(verdict))
                true
            }

            is NetworkGateway.Admission.DeferUntil -> {
                node.readyAtMs = maxOf(node.readyAtMs ?: verdict.monotonicAtMs, verdict.monotonicAtMs)
                true
            }

            is NetworkGateway.Admission.WaitSignal -> {
                val poolExhausted =
                    gateway.ledger.activeDataTotal >= gateway.configState.value.globalMaxConcurrent ||
                        verdict.bucketId == "pool:mediaProbe" ||
                        verdict.bucketId == "pool:sharedElastic"
                if (!poolExhausted) skippedHosts.add(node.egress.host)
                !poolExhausted
            }
        }
    }

    private fun pumpBusinessDataLocked(nowMs: Long) {
        val skipped = HashSet<WaiterNode>()
        var keepGoing = true
        while (keepGoing) {
            val best = selectNextBusinessCandidateLocked(nowMs, skipped)
            keepGoing = best != null && stepBusinessNodeLocked(best, nowMs, skipped)
        }
    }

    private fun selectNextBusinessCandidateLocked(
        nowMs: Long,
        skipped: Set<WaiterNode>,
    ): WaiterNode? {
        val candidates =
            businessWaiters.filter { node ->
                !node.isControl &&
                    node !in skipped &&
                    isReady(node, nowMs) &&
                    !gateway.cooldownAndFreeze.isAuthFrozenFor(node.egress)
            }
        if (candidates.isEmpty()) return null
        return SourceConcurrencyPolicy.selectFairCandidate(
            candidates = candidates,
            demandOf = { node -> agedDemand(node, nowMs) },
            sourceKeyOf = { node -> node.egress.sourceKey.takeIf { it.isNotBlank() } ?: node.egress.host },
            sequenceOf = { node -> node.sequence },
            capacity =
                SourceConcurrencyPolicy.SourceCapacityLookup(
                    activeCountOf = gateway.ledger::activeCountForSource,
                    effectiveCapOf = { node ->
                        gateway.effectiveCapFor(node.egress.sourceKey.ifBlank { node.egress.host }, node.egress.host, nowMs)
                    },
                ),
        )
    }

    private fun stepBusinessNodeLocked(
        best: WaiterNode,
        nowMs: Long,
        skipped: MutableSet<WaiterNode>,
    ): Boolean =
        when (val verdict = gateway.tryAdmitLocked(best.egress, best.context, best.leaseHolderJob, nowMs, false)) {
            is NetworkGateway.Admission.Grant -> {
                businessWaiters.remove(best)
                best.result.complete(NetworkGateway.LeaseOutcome.Executed(verdict.lease))
                true
            }

            is NetworkGateway.Admission.FailFast,
            is NetworkGateway.Admission.SwitchHop,
            -> {
                businessWaiters.remove(best)
                best.result.complete(NetworkGateway.LeaseOutcome.Refused(verdict))
                true
            }

            is NetworkGateway.Admission.DeferUntil -> {
                best.readyAtMs = maxOf(best.readyAtMs ?: verdict.monotonicAtMs, verdict.monotonicAtMs)
                skipped.add(best)
                true
            }

            is NetworkGateway.Admission.WaitSignal -> {
                val physicallyFull = gateway.ledger.activeDataTotal >= gateway.configState.value.globalMaxConcurrent
                if (!physicallyFull) skipped.add(best)
                !physicallyFull
            }
        }

    @Suppress("LongMethod", "ReturnCount", "LongParameterList")
    private fun enqueueWaiterLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        callerJob: Job?,
        leaseHolderJob: Job?,
        readyAtMs: Long?,
        nowMs: Long,
    ): EnqueueOutcome {
        val isMedia = egress.trafficClass == NetworkTrafficClass.MediaProbe
        val isControl = egress.trafficClass == NetworkTrafficClass.AuthControl
        if (isMedia) {
            if (mediaWaiters.size >= MAX_MEDIA_QUEUE) {
                val oldest = mediaWaiters.removeFirst()
                NetworkGatewayDiagnostics.reportQueueFallback(
                    reporter = gateway.reporter,
                    fallbackKind = "MediaQueueDropOldest",
                    severity = DiagnosticSeverity.WARN,
                    outcome = "dropped",
                    egress = oldest.egress,
                    context = oldest.context,
                    stage = "media-queue",
                    extraData =
                        mapOf(
                            "queued" to mediaWaiters.size.toString(),
                            "maxMediaQueue" to MAX_MEDIA_QUEUE.toString(),
                            "droppedOperationId" to oldest.context.operationId,
                        ),
                )
                oldest.result.complete(
                    NetworkGateway.LeaseOutcome.Refused(
                        NetworkGateway.Admission.FailFast(FailureCode.ResourceStuck, reason = "mediaQueueDropOldest"),
                    ),
                )
            }
        } else {
            val config = gateway.configState.value
            val hardCap = config.maxQueueCapacity.coerceAtLeast(1)
            val watermark = config.spareShedWatermark.coerceIn(MIN_SPARE_SHED_WATERMARK, MAX_SPARE_SHED_WATERMARK)
            val spareThreshold = ceil(hardCap * watermark).toInt().coerceAtLeast(1)
            if (context.effectiveDemand() == TaskDemand.SpareCapacityOnly && businessWaiters.size >= spareThreshold) {
                NetworkGatewayDiagnostics.reportQueueFallback(
                    reporter = gateway.reporter,
                    fallbackKind = "QueueWatermarkShed",
                    severity = DiagnosticSeverity.WARN,
                    outcome = "shed",
                    egress = egress,
                    context = context,
                    stage = "network-queue",
                    extraData =
                        mapOf(
                            "queued" to businessWaiters.size.toString(),
                            "threshold" to spareThreshold.toString(),
                            "hardCap" to hardCap.toString(),
                        ),
                )
                return EnqueueOutcome.Refused(
                    NetworkGateway.Admission.FailFast(FailureCode.ResourceStuck, reason = "queueWatermarkShed"),
                )
            }
            if (businessWaiters.size >= hardCap) {
                NetworkGatewayDiagnostics.reportQueueFallback(
                    reporter = gateway.reporter,
                    fallbackKind = "QueueCapacitySaturated",
                    severity = DiagnosticSeverity.ERROR,
                    outcome = "rejected",
                    egress = egress,
                    context = context,
                    stage = "network-queue",
                    extraData = mapOf("queued" to businessWaiters.size.toString(), "hardCap" to hardCap.toString()),
                )
                return EnqueueOutcome.Refused(
                    NetworkGateway.Admission.FailFast(FailureCode.ResourceStuck, reason = "queueCapacitySaturated"),
                )
            }
        }
        val node =
            WaiterNode(
                sequence = nextWaiterSequence++,
                egress = egress,
                context = context,
                callerJob = callerJob,
                leaseHolderJob = leaseHolderJob,
                isControl = isControl,
                isMedia = isMedia,
                enqueuedAtMs = nowMs,
                readyAtMs = readyAtMs,
                limitMs = if (isMedia) MEDIA_QUEUE_WAIT_TIMEOUT_MS else BUSINESS_QUEUE_WAIT_TIMEOUT_MS,
                frozenSinceMs = if (!isControl && !isMedia && gateway.cooldownAndFreeze.isAuthFrozenFor(egress)) nowMs else null,
            )
        if (isMedia) mediaWaiters.addLast(node) else businessWaiters.add(node)
        return EnqueueOutcome.Enqueued(node)
    }

    private fun removeWaiterLocked(node: WaiterNode) {
        if (node.isMedia) mediaWaiters.remove(node) else businessWaiters.remove(node)
    }

    private fun agedDemand(
        node: WaiterNode,
        nowMs: Long,
    ): TaskDemand {
        val demand = node.context.effectiveDemand()
        val waitedMs = (nowMs - node.enqueuedAtMs).coerceAtLeast(0L)
        if (gateway.cooldownAndFreeze.isAuthFrozenFor(node.egress) || waitedMs < AGING_THRESHOLD_MS) return demand
        return when (demand) {
            TaskDemand.SpareCapacityOnly -> TaskDemand.NormalProgress
            TaskDemand.NormalProgress -> TaskDemand.ForegroundNeeded
            TaskDemand.ForegroundNeeded -> TaskDemand.ForegroundNeeded
        }
    }

    private fun isReady(
        node: WaiterNode,
        nowMs: Long,
    ): Boolean = node.readyAtMs?.let { nowMs >= it } ?: true

    companion object {
        private const val MIN_SPARE_SHED_WATERMARK = 0.1
        private const val MAX_SPARE_SHED_WATERMARK = 1.0
        const val MAX_MEDIA_QUEUE = 64
        const val AGING_THRESHOLD_MS = 10_000L
        const val BUSINESS_QUEUE_WAIT_TIMEOUT_MS = 30_000L
        const val MEDIA_QUEUE_WAIT_TIMEOUT_MS = 15_000L
    }
}
