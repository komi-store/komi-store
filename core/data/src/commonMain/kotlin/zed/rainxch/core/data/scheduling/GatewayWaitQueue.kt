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
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.SceneTicket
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
    var activeStallFloorMs: Long = enqueuedAtMs,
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

private enum class MediaStepOutcome { Continue, DataPoolFull, StaticMuxFull }

private enum class OrphanSweepVerdict { KeepNormal, InGrace, Reaped }

// Direct In-Lock Lease Grant wait queue: waiters enqueue once and never requeue or pass batons;
// pumpLocked grants leases atomically under the shared gateway mutex and cleanupWaiter reclaims
// any lease granted in the cancellation or onWait-failure race window.
@Suppress("TooManyFunctions")
internal class GatewayWaitQueue(
    private val gateway: DefaultNetworkGateway,
) {
    private val businessWaiters = LinkedHashSet<WaiterNode>()
    private val mediaWaiters = LinkedHashSet<WaiterNode>()
    private var nextWaiterSequence = 1L
    private var lastStaticMediaProgressAtMs = 0L
    private var lastDataPoolProgressAtMs = 0L
    private var mediaHighWatermarkWarned = false
    private var businessHighWatermarkWarned = false

    fun recordPoolProgressLocked(
        isStaticMediaMux: Boolean,
        nowMs: Long,
    ) {
        if (isStaticMediaMux) {
            if (nowMs > lastStaticMediaProgressAtMs) lastStaticMediaProgressAtMs = nowMs
        } else {
            if (nowMs > lastDataPoolProgressAtMs) lastDataPoolProgressAtMs = nowMs
        }
    }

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

    // Due now instead of null: the time a waiter spent held back must not count towards its stall limit.
    fun clearDeferredReadinessLocked(nowMs: Long) {
        (businessWaiters + mediaWaiters).forEach { it.readyAtMs = it.readyAtMs?.let { nowMs } }
    }

    fun earliestDeadlineAtMs(nowMs: Long): Long? {
        var earliest: Long? = null

        fun consider(candidate: Long) {
            if (earliest == null || candidate < earliest!!) earliest = candidate
        }

        fun scan(nodes: Iterable<WaiterNode>) {
            for (node in nodes) {
                val readyAt = node.readyAtMs
                readyAt?.let(::consider)
                val orphanWake = orphanDeadlineAtMs(node)
                if (orphanWake != null) {
                    consider(orphanWake)
                } else if (node.frozenSinceMs == null && (readyAt == null || nowMs >= readyAt)) {
                    stallDeadlineAtMs(node)?.let(::consider)
                }
            }
        }
        scan(businessWaiters)
        scan(mediaWaiters)
        return earliest
    }

    private fun orphanDeadlineAtMs(node: WaiterNode): Long? {
        val residency = node.context.effectiveResidency() as? RequestResidency.SceneBound
        val registry = gateway.sceneRegistry
        val inactiveSince =
            if (residency != null && registry != null && !registry.isVisible(residency.ticket)) {
                registry.invisibleSinceMonotonicMs(residency.ticket)
            } else {
                null
            }
        return inactiveSince?.plus(SCENE_ORPHAN_GRACE_MS)
    }

    private fun lastProgressAtMsFor(node: WaiterNode): Long =
        if (node.isMedia && gateway.isStaticMediaMuxCandidateLocked(node.egress)) {
            lastStaticMediaProgressAtMs
        } else {
            lastDataPoolProgressAtMs
        }

    // A download has none: it waits for its turn, however long the one before it takes.
    private fun stallDeadlineAtMs(node: WaiterNode): Long? {
        if (node.egress.trafficClass == NetworkTrafficClass.BulkTransfer) return null
        val base = maxOf(node.activeStallFloorMs, node.readyAtMs ?: node.enqueuedAtMs, lastProgressAtMsFor(node))
        return base + node.limitMs
    }

    private fun isSceneDeactivated(context: NetworkAttemptContext): Boolean {
        val residency = context.effectiveResidency()
        return residency is RequestResidency.SceneBound && gateway.sceneRegistry?.isDeactivated(residency.ticket) == true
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
        if (isWaiterReady(node, nowMs)) {
            // A readyAtMs left in the past would arm the timer again every millisecond.
            node.activeStallFloorMs = maxOf(node.activeStallFloorMs, node.readyAtMs ?: node.activeStallFloorMs)
            node.readyAtMs = null
        }
        val orphanVerdict = checkOrphanedSceneWaiterLocked(node, nowMs)
        if (orphanVerdict != OrphanSweepVerdict.KeepNormal) return orphanVerdict == OrphanSweepVerdict.Reaped
        if (!node.isControl && !node.isMedia && gateway.cooldownAndFreeze.isAuthFrozenFor(node.egress)) {
            if (node.frozenSinceMs == null) node.frozenSinceMs = nowMs
            return false
        }
        unfreezeWaiterIfNeededLocked(node, nowMs)
        if (node.readyAtMs == null && stallDeadlineAtMs(node)?.let { nowMs >= it } == true) {
            completeWaiterTimeoutLocked(gateway, node)
            return true
        }
        return applySweepDecisionLocked(node, nowMs)
    }

    private fun unfreezeWaiterIfNeededLocked(
        node: WaiterNode,
        nowMs: Long,
    ) {
        val startedAt = node.frozenSinceMs ?: return
        val preFreezeBase = maxOf(node.activeStallFloorMs, node.readyAtMs ?: node.enqueuedAtMs, lastProgressAtMsFor(node))
        val effectiveFreeze = (nowMs - maxOf(startedAt, preFreezeBase)).coerceAtLeast(0L)
        node.activeStallFloorMs = preFreezeBase + effectiveFreeze
        node.frozenSinceMs = null
    }

    private fun checkOrphanedSceneWaiterLocked(
        node: WaiterNode,
        nowMs: Long,
    ): OrphanSweepVerdict {
        val residency = node.context.effectiveResidency() as? RequestResidency.SceneBound
        val registry = gateway.sceneRegistry
        val inactiveSince =
            if (residency != null && registry != null && !registry.isVisible(residency.ticket)) {
                registry.invisibleSinceMonotonicMs(residency.ticket)
            } else {
                null
            }
        return when {
            inactiveSince == null || residency == null || registry == null -> {
                OrphanSweepVerdict.KeepNormal
            }

            nowMs - inactiveSince < SCENE_ORPHAN_GRACE_MS -> {
                OrphanSweepVerdict.InGrace
            }

            else -> {
                reapOrphanedSceneWaiterLocked(gateway, node, residency.ticket, registry.activeTicket(residency.ticket.slot))
                OrphanSweepVerdict.Reaped
            }
        }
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

    private fun pumpControlLocked(nowMs: Long) {
        val readyControl =
            businessWaiters
                .filter { it.isControl && isWaiterReady(it, nowMs) }
                .sortedWith(compareByDescending<WaiterNode> { it.context.effectiveDemand().priority }.thenBy { it.sequence })
        for (node in readyControl) {
            when (val verdict = gateway.tryAdmitLocked(node.egress, node.context, node.leaseHolderJob, nowMs, false)) {
                is NetworkGateway.Admission.Grant -> {
                    removeAndCompleteLocked(node, NetworkGateway.LeaseOutcome.Executed(verdict.lease))
                }

                is NetworkGateway.Admission.FailFast,
                is NetworkGateway.Admission.SwitchHop,
                -> {
                    removeAndCompleteLocked(node, NetworkGateway.LeaseOutcome.Refused(verdict))
                }

                is NetworkGateway.Admission.WaitSignal -> {
                    break
                }

                is NetworkGateway.Admission.DeferUntil -> {
                    node.readyAtMs =
                        maxOf(node.readyAtMs ?: verdict.monotonicAtMs, verdict.monotonicAtMs)
                }
            }
        }
    }

    private fun pumpMediaLocked(nowMs: Long) {
        if (mediaWaiters.isEmpty()) return
        val skippedHosts = HashSet<String>()
        var dataPoolExhausted = false
        var staticMuxExhausted = false
        val snapshot = mediaWaiters.toList()
        var index = 0
        while (index < snapshot.size && !(dataPoolExhausted && staticMuxExhausted)) {
            val node = snapshot[index++]
            if (shouldAttemptMediaNodeLocked(node, nowMs, skippedHosts, dataPoolExhausted, staticMuxExhausted)) {
                when (stepMediaNodeLocked(node, nowMs, skippedHosts)) {
                    MediaStepOutcome.Continue -> Unit
                    MediaStepOutcome.DataPoolFull -> dataPoolExhausted = true
                    MediaStepOutcome.StaticMuxFull -> staticMuxExhausted = true
                }
            }
        }
    }

    private fun shouldAttemptMediaNodeLocked(
        node: WaiterNode,
        nowMs: Long,
        skippedHosts: Set<String>,
        dataPoolExhausted: Boolean,
        staticMuxExhausted: Boolean,
    ): Boolean {
        if (isSceneDeactivated(node.context) || !isWaiterReady(node, nowMs) || node.egress.host in skippedHosts) return false
        val isStaticCandidate = gateway.isStaticMediaMuxCandidateLocked(node.egress)
        return if (isStaticCandidate) !staticMuxExhausted else !dataPoolExhausted
    }

    private fun stepMediaNodeLocked(
        node: WaiterNode,
        nowMs: Long,
        skippedHosts: MutableSet<String>,
    ): MediaStepOutcome =
        when (val verdict = gateway.tryAdmitLocked(node.egress, node.context, node.leaseHolderJob, nowMs, false)) {
            is NetworkGateway.Admission.Grant -> {
                removeAndCompleteLocked(node, NetworkGateway.LeaseOutcome.Executed(verdict.lease))
                MediaStepOutcome.Continue
            }

            is NetworkGateway.Admission.FailFast,
            is NetworkGateway.Admission.SwitchHop,
            -> {
                removeAndCompleteLocked(node, NetworkGateway.LeaseOutcome.Refused(verdict))
                MediaStepOutcome.Continue
            }

            is NetworkGateway.Admission.DeferUntil -> {
                node.readyAtMs = maxOf(node.readyAtMs ?: verdict.monotonicAtMs, verdict.monotonicAtMs)
                MediaStepOutcome.Continue
            }

            is NetworkGateway.Admission.WaitSignal -> {
                classifyMediaWaitSignal(gateway, node.egress.host, verdict.bucketId, skippedHosts)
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
                    !isSceneDeactivated(node.context) &&
                    isWaiterReady(node, nowMs) &&
                    !gateway.cooldownAndFreeze.isAuthFrozenFor(node.egress)
            }
        if (candidates.isEmpty()) return null
        return SourceConcurrencyPolicy.selectFairCandidate(
            candidates = candidates,
            demandOf = { node -> agedWaiterDemand(gateway, node, nowMs) },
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
                removeAndCompleteLocked(best, NetworkGateway.LeaseOutcome.Executed(verdict.lease))
                true
            }

            is NetworkGateway.Admission.FailFast,
            is NetworkGateway.Admission.SwitchHop,
            -> {
                removeAndCompleteLocked(best, NetworkGateway.LeaseOutcome.Refused(verdict))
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

    @Suppress("ReturnCount", "LongParameterList")
    private fun enqueueAsDecisionLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        callerJob: Job?,
        leaseHolderJob: Job?,
        readyAtMs: Long?,
        nowMs: Long,
        waitReason: TaskWaitReason,
    ): EntryDecision {
        val isMedia = egress.trafficClass == NetworkTrafficClass.MediaProbe
        val isControl = egress.trafficClass == NetworkTrafficClass.AuthControl
        if (!isControl && isSceneDeactivated(context)) {
            return EntryDecision.Immediate(
                NetworkGateway.LeaseOutcome.Refused(
                    NetworkGateway.Admission.FailFast(FailureCode.Unexpected, reason = "sceneDeactivated"),
                ),
            )
        }
        val refusal = checkQueueRefusalLocked(egress, context, isControl, isMedia)
        if (refusal != null) return EntryDecision.Immediate(NetworkGateway.LeaseOutcome.Refused(refusal))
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
        if (isMedia) mediaWaiters.add(node) else businessWaiters.add(node)
        return EntryDecision.Queued(node, waitReason)
    }

    private fun checkQueueRefusalLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        isControl: Boolean,
        isMedia: Boolean,
    ): NetworkGateway.Admission? =
        when {
            !isControl && context.effectiveResidency() is RequestResidency.SceneBound -> {
                checkForegroundQueueAdmissionLocked(
                    gateway = gateway,
                    egress = egress,
                    context = context,
                    isMedia = isMedia,
                    queued = if (isMedia) mediaWaiters.size else businessWaiters.size,
                    markWarned = { markHighWatermarkWarnedLocked(isMedia) },
                )
            }

            isMedia && mediaWaiters.size >= NON_SCENE_MEDIA_QUEUE_CAP -> {
                NetworkGatewayDiagnostics.reportAndRefuseQueue(
                    gateway.reporter,
                    egress,
                    context,
                    "MediaQueueCapacitySaturated",
                    DiagnosticSeverity.WARN,
                    "rejected",
                    "media-queue",
                    "mediaQueueCapacitySaturated",
                    mapOf("queued" to mediaWaiters.size.toString(), "hardCap" to NON_SCENE_MEDIA_QUEUE_CAP.toString()),
                )
            }

            !isMedia -> {
                checkNonSceneBusinessQueueAdmissionLocked(gateway, egress, context, businessWaiters.size)
            }

            else -> {
                null
            }
        }

    private fun removeAndCompleteLocked(
        node: WaiterNode,
        outcome: NetworkGateway.LeaseOutcome<NetworkGateway.Lease>,
    ) {
        removeWaiterLocked(node)
        node.result.complete(outcome)
    }

    private fun markHighWatermarkWarnedLocked(isMedia: Boolean): Boolean {
        val already = if (isMedia) mediaHighWatermarkWarned else businessHighWatermarkWarned
        if (already) return false
        if (isMedia) mediaHighWatermarkWarned = true else businessHighWatermarkWarned = true
        return true
    }

    private fun resetHighWatermarkIfBelowLocked(isMedia: Boolean) {
        if (isMedia && mediaWaiters.size < HIGH_QUEUE_OBSERVATION_WATERMARK) {
            mediaHighWatermarkWarned = false
        } else if (!isMedia && businessWaiters.size < HIGH_QUEUE_OBSERVATION_WATERMARK) {
            businessHighWatermarkWarned = false
        }
    }

    private fun removeWaiterLocked(node: WaiterNode) {
        if (node.isMedia) {
            mediaWaiters.remove(node)
            resetHighWatermarkIfBelowLocked(isMedia = true)
        } else {
            businessWaiters.remove(node)
            resetHighWatermarkIfBelowLocked(isMedia = false)
        }
    }

    companion object {
        const val NON_SCENE_MEDIA_QUEUE_CAP = 128
        const val HIGH_QUEUE_OBSERVATION_WATERMARK = 1_024
        const val PHYSICAL_SAFETY_QUEUE_CAP = 8_192
        const val SCENE_ORPHAN_GRACE_MS = 500L
        const val AGING_THRESHOLD_MS = 10_000L
        const val BUSINESS_QUEUE_WAIT_TIMEOUT_MS = 30_000L
        const val MEDIA_QUEUE_WAIT_TIMEOUT_MS = 15_000L
    }
}

private const val MIN_SPARE_SHED_WATERMARK = 0.1
private const val MAX_SPARE_SHED_WATERMARK = 1.0

private fun isWaiterReady(
    node: WaiterNode,
    nowMs: Long,
): Boolean = node.readyAtMs?.let { nowMs >= it } ?: true

private fun agedWaiterDemand(
    gateway: DefaultNetworkGateway,
    node: WaiterNode,
    nowMs: Long,
): TaskDemand {
    val demand = node.context.effectiveDemand()
    val waitedMs = (nowMs - node.enqueuedAtMs).coerceAtLeast(0L)
    if (gateway.cooldownAndFreeze.isAuthFrozenFor(node.egress) || waitedMs < GatewayWaitQueue.AGING_THRESHOLD_MS) return demand
    return when (demand) {
        TaskDemand.SpareCapacityOnly -> TaskDemand.NormalProgress
        TaskDemand.NormalProgress -> TaskDemand.ForegroundNeeded
        TaskDemand.ForegroundNeeded -> TaskDemand.ForegroundNeeded
    }
}

private fun classifyMediaWaitSignal(
    gateway: DefaultNetworkGateway,
    host: String,
    bucketId: String,
    skippedHosts: MutableSet<String>,
): MediaStepOutcome =
    when {
        bucketId == GatewayBucketLedger.STATIC_MEDIA_POOL_BUCKET_ID -> {
            MediaStepOutcome.StaticMuxFull
        }

        gateway.ledger.activeDataTotal >= gateway.configState.value.globalMaxConcurrent ||
            bucketId == "pool:mediaProbe" ||
            bucketId == "pool:sharedElastic" -> {
            MediaStepOutcome.DataPoolFull
        }

        else -> {
            skippedHosts.add(host)
            MediaStepOutcome.Continue
        }
    }

private fun reapOrphanedSceneWaiterLocked(
    gateway: DefaultNetworkGateway,
    node: WaiterNode,
    originTicket: SceneTicket,
    activeSlotTicket: SceneTicket?,
) {
    NetworkGatewayDiagnostics.reportOrphanedSceneWaiterReaped(
        gateway.reporter,
        node,
        originTicket,
        activeSlotTicket,
    )
    node.result.complete(
        NetworkGateway.LeaseOutcome.Refused(
            NetworkGateway.Admission.FailFast(FailureCode.ResourceStuck, reason = "orphanedSceneWaiter"),
        ),
    )
}

private fun completeWaiterTimeoutLocked(
    gateway: DefaultNetworkGateway,
    node: WaiterNode,
) {
    val reason = NetworkGatewayDiagnostics.reportWaiterStallTimeout(gateway.reporter, node.egress, node.context, node.isMedia)
    node.result.complete(
        NetworkGateway.LeaseOutcome.Refused(
            NetworkGateway.Admission.FailFast(FailureCode.ResourceStuck, reason = reason),
        ),
    )
}

@Suppress("LongParameterList")
private fun checkForegroundQueueAdmissionLocked(
    gateway: DefaultNetworkGateway,
    egress: NetworkEgress,
    context: NetworkAttemptContext,
    isMedia: Boolean,
    queued: Int,
    markWarned: () -> Boolean,
): NetworkGateway.Admission? {
    val stage = if (isMedia) "media-queue" else "network-queue"
    if (queued >= GatewayWaitQueue.PHYSICAL_SAFETY_QUEUE_CAP) {
        return NetworkGatewayDiagnostics.reportAndRefuseQueue(
            gateway.reporter,
            egress,
            context,
            "PhysicalQueueSafetyCapReached",
            DiagnosticSeverity.ERROR,
            "rejected",
            stage,
            "physicalQueueSafetyCapReached",
            mapOf("queued" to queued.toString(), "safetyCap" to GatewayWaitQueue.PHYSICAL_SAFETY_QUEUE_CAP.toString()),
        )
    }
    if (queued >= GatewayWaitQueue.HIGH_QUEUE_OBSERVATION_WATERMARK && markWarned()) {
        NetworkGatewayDiagnostics.reportQueueFallback(
            gateway.reporter,
            "ForegroundQueueHighWatermark",
            DiagnosticSeverity.WARN,
            "observed",
            egress,
            context,
            stage,
            extraData = mapOf("queued" to queued.toString(), "watermark" to GatewayWaitQueue.HIGH_QUEUE_OBSERVATION_WATERMARK.toString()),
        )
    }
    return null
}

private fun checkNonSceneBusinessQueueAdmissionLocked(
    gateway: DefaultNetworkGateway,
    egress: NetworkEgress,
    context: NetworkAttemptContext,
    queued: Int,
): NetworkGateway.Admission? {
    val config = gateway.configState.value
    val hardCap = config.maxQueueCapacity.coerceAtLeast(1)
    val watermark = config.spareShedWatermark.coerceIn(MIN_SPARE_SHED_WATERMARK, MAX_SPARE_SHED_WATERMARK)
    val spareThreshold = ceil(hardCap * watermark).toInt().coerceAtLeast(1)
    return when {
        context.effectiveDemand() == TaskDemand.SpareCapacityOnly && queued >= spareThreshold -> {
            NetworkGatewayDiagnostics.reportAndRefuseQueue(
                gateway.reporter,
                egress,
                context,
                "QueueWatermarkShed",
                DiagnosticSeverity.WARN,
                "shed",
                "network-queue",
                "queueWatermarkShed",
                mapOf("queued" to queued.toString(), "threshold" to spareThreshold.toString(), "hardCap" to hardCap.toString()),
            )
        }

        queued >= hardCap -> {
            NetworkGatewayDiagnostics.reportAndRefuseQueue(
                gateway.reporter,
                egress,
                context,
                "QueueCapacitySaturated",
                DiagnosticSeverity.ERROR,
                "rejected",
                "network-queue",
                "queueCapacitySaturated",
                mapOf("queued" to queued.toString(), "hardCap" to hardCap.toString()),
            )
        }

        else -> {
            null
        }
    }
}
