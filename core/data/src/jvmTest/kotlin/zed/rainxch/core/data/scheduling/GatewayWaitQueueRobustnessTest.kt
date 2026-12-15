package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Suppress("LargeClass", "LongMethod", "MagicNumber", "CyclomaticComplexMethod", "TooGenericExceptionCaught")
class GatewayWaitQueueRobustnessTest {
    @Test
    fun cancelling_a_woken_waiter_while_it_reacquires_the_mutex_passes_the_baton() =
        runBlocking {
            val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                var grantOnAdmit = false
                val (queue, mutex) =
                    buildQueue(
                        scope = queueScope,
                        clock = clock,
                        admit = { _, _, _ ->
                            if (grantOnAdmit) {
                                NetworkGateway.Admission.Grant(NetworkGateway.Lease(1))
                            } else {
                                NetworkGateway.Admission.WaitSignal("test-bucket")
                            }
                        },
                        classify = { WaitAdmission.Grantable(controlPool = false, priority = 0) },
                    )
                val queuedA = CompletableDeferred<Unit>()
                val queuedB = CompletableDeferred<Unit>()
                val grantedB = CompletableDeferred<Unit>()
                val jobA =
                    launch {
                        queue.awaitLease(
                            egress = egress("a"),
                            context = context("A", TaskDemand.NormalProgress),
                            onWait = { queuedA.complete(Unit) },
                            onGranted = {},
                        )
                    }
                withTimeout(5_000L) { queuedA.await() }
                val jobB =
                    launch {
                        queue.awaitLease(
                            egress = egress("b"),
                            context = context("B", TaskDemand.NormalProgress),
                            onWait = { queuedB.complete(Unit) },
                            onGranted = { grantedB.complete(Unit) },
                        )
                    }
                withTimeout(5_000L) { queuedB.await() }

                // Wake only A while holding the mutex, let it block on re-acquiring it, then cancel it.
                mutex.lock()
                try {
                    queue.wakeNextWaitersLocked()
                    yield()
                    jobA.cancel()
                    yield()
                    grantOnAdmit = true
                } finally {
                    mutex.unlock()
                }

                withTimeout(5_000L) { grantedB.await() }
                jobB.join()
                jobA.join()
                assertTrue(jobA.isCancelled)
            } finally {
                queueScope.cancel()
            }
        }

    @Test
    fun onwait_failure_removes_waiter_and_passes_the_baton() =
        runBlocking {
            val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                var grantOnAdmit = false
                val (queue, mutex) =
                    buildQueue(
                        scope = queueScope,
                        clock = clock,
                        admit = { _, _, _ ->
                            if (grantOnAdmit) {
                                NetworkGateway.Admission.Grant(NetworkGateway.Lease(1))
                            } else {
                                NetworkGateway.Admission.WaitSignal("test-bucket")
                            }
                        },
                        classify = { WaitAdmission.Grantable(controlPool = false, priority = 0) },
                    )
                val failing =
                    async {
                        runCatching {
                            queue.awaitLease(
                                egress = egress("failing"),
                                context = context("F", TaskDemand.NormalProgress),
                                onWait = { throw IllegalStateException("onWait boom") },
                                onGranted = {},
                            )
                        }
                    }
                val result = withTimeout(5_000L) { failing.await() }
                assertTrue(result.exceptionOrNull() is IllegalStateException)

                val queuedB = CompletableDeferred<Unit>()
                val grantedB = CompletableDeferred<Unit>()
                val jobB =
                    launch {
                        queue.awaitLease(
                            egress = egress("b"),
                            context = context("B", TaskDemand.NormalProgress),
                            onWait = { queuedB.complete(Unit) },
                            onGranted = { grantedB.complete(Unit) },
                        )
                    }
                withTimeout(5_000L) { queuedB.await() }
                grantOnAdmit = true
                mutex.withLock { queue.wakeNextWaitersLocked() }
                withTimeout(5_000L) { grantedB.await() }
                jobB.join()
            } finally {
                queueScope.cancel()
            }
        }

    @Test
    fun requeued_waiter_keeps_original_sequence_for_fifo_fairness() =
        runBlocking {
            val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                var grantOnAdmit = false
                var bGrantable = false
                val (queue, mutex) =
                    buildQueue(
                        scope = queueScope,
                        clock = clock,
                        admit = { _, _, _ ->
                            if (grantOnAdmit) {
                                NetworkGateway.Admission.Grant(NetworkGateway.Lease(1))
                            } else {
                                NetworkGateway.Admission.WaitSignal("test-bucket")
                            }
                        },
                        classify = { node ->
                            if (node.context.operationId == "B" && !bGrantable) {
                                WaitAdmission.Skip
                            } else {
                                WaitAdmission.Grantable(controlPool = false, priority = 0)
                            }
                        },
                    )
                val aWaitCalls = AtomicInteger(0)
                val queuedA = CompletableDeferred<Unit>()
                val grantedA = CompletableDeferred<Unit>()
                val grantedB = CompletableDeferred<Unit>()
                val jobA =
                    launch {
                        queue.awaitLease(
                            egress = egress("a"),
                            context = context("A", TaskDemand.NormalProgress),
                            onWait = {
                                aWaitCalls.incrementAndGet()
                                queuedA.complete(Unit)
                            },
                            onGranted = { grantedA.complete(Unit) },
                        )
                    }
                withTimeout(5_000L) { queuedA.await() }

                // Wake A once; B is enqueued (UNDISPATCHED) before A requeues, so a reset A sequence
                // would put A behind B instead of preserving its original FIFO seniority.
                mutex.withLock { queue.wakeNextWaitersLocked() }
                val queuedB = CompletableDeferred<Unit>()
                val jobB =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        queue.awaitLease(
                            egress = egress("b"),
                            context = context("B", TaskDemand.NormalProgress),
                            onWait = { queuedB.complete(Unit) },
                            onGranted = { grantedB.complete(Unit) },
                        )
                    }
                withTimeout(5_000L) { queuedB.await() }
                withTimeout(5_000L) {
                    while (aWaitCalls.get() < 2) delay(1L)
                }

                bGrantable = true
                grantOnAdmit = true
                mutex.withLock { queue.wakeNextWaitersLocked() }
                bGrantable = false
                withTimeout(5_000L) { grantedA.await() }
                assertFalse(grantedB.isCompleted)
                jobA.join()
                jobB.cancel()
                jobB.join()
            } finally {
                queueScope.cancel()
            }
        }

    @Test
    fun requeued_waiter_keeps_original_enqueue_time_for_aging() =
        runBlocking {
            val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                var grantOnAdmit = false
                var bGrantable = false
                val (queue, mutex) =
                    buildQueue(
                        scope = queueScope,
                        clock = clock,
                        admit = { _, _, _ ->
                            if (grantOnAdmit) {
                                NetworkGateway.Admission.Grant(NetworkGateway.Lease(1))
                            } else {
                                NetworkGateway.Admission.WaitSignal("test-bucket")
                            }
                        },
                        classify = { node ->
                            if (node.context.operationId == "B" && !bGrantable) {
                                WaitAdmission.Skip
                            } else {
                                WaitAdmission.Grantable(controlPool = false, priority = 0)
                            }
                        },
                    )
                val aWaitCalls = AtomicInteger(0)
                val queuedA = CompletableDeferred<Unit>()
                val grantedA = CompletableDeferred<Unit>()
                val grantedB = CompletableDeferred<Unit>()
                val jobA =
                    launch {
                        queue.awaitLease(
                            egress = egress("a"),
                            context = context("A", TaskDemand.NormalProgress),
                            onWait = {
                                aWaitCalls.incrementAndGet()
                                queuedA.complete(Unit)
                            },
                            onGranted = { grantedA.complete(Unit) },
                        )
                    }
                withTimeout(5_000L) { queuedA.await() }

                clock.advanceMs(DefaultNetworkGateway.AGING_THRESHOLD_MS + 5_000L)
                mutex.withLock { queue.wakeNextWaitersLocked() }
                val queuedB = CompletableDeferred<Unit>()
                val jobB =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        queue.awaitLease(
                            egress = egress("b"),
                            context = context("B", TaskDemand.NormalProgress),
                            onWait = { queuedB.complete(Unit) },
                            onGranted = { grantedB.complete(Unit) },
                        )
                    }
                withTimeout(5_000L) { queuedB.await() }
                withTimeout(5_000L) {
                    while (aWaitCalls.get() < 2) delay(1L)
                }

                // B was queued at t=16_000 while A has been waiting since t=1_000; only an A that kept
                // its original enqueue time ages into ForegroundNeeded and outranks B.
                bGrantable = true
                grantOnAdmit = true
                mutex.withLock { queue.wakeNextWaitersLocked() }
                bGrantable = false
                withTimeout(5_000L) { grantedA.await() }
                assertFalse(grantedB.isCompleted)
                jobA.join()
                jobB.cancel()
                jobB.join()
            } finally {
                queueScope.cancel()
            }
        }

    @Test
    fun preview_request_window_defer_does_not_prune_the_real_window() {
        val ledger = GatewayBucketLedger()
        val egress =
            NetworkEgress(
                host = "window.example",
                credentialGroup = "g:window",
                trafficClass = NetworkTrafficClass.BatchScan,
                source = NetworkSource.Browse,
                sourceKey = "window-source",
            )
        val context = NetworkAttemptContext(operationId = "window-op", owner = "tests")
        val reservation =
            ledger.reserveDataBucketsAndWindow(
                GatewayBucketLedger.DataReserveRequest(
                    egress = egress,
                    pool = DataPoolKind.BatchScan,
                    context = context,
                    windowKey = "window-key",
                    requestsPerWindow = 1,
                    requestWindowMs = 1_000L,
                    nowMs = 0L,
                    holderJob = null,
                    onLeak = {},
                ),
            )
        assertTrue(reservation.admission is NetworkGateway.Admission.Grant)

        // A preview far in the future must not drop the stored timestamp.
        assertEquals(null, ledger.previewRequestWindowDeferUntil("window-key", 5_000L, 1, 1_000L))
        assertEquals(1_000L, ledger.previewRequestWindowDeferUntil("window-key", 500L, 1, 1_000L))

        // The real peek still prunes, proving the preview above was the read-only path.
        assertEquals(null, ledger.peekRequestWindowDeferUntil("window-key", 5_000L, 1, 1_000L))
        assertEquals(null, ledger.previewRequestWindowDeferUntil("window-key", 500L, 1, 1_000L))
    }

    private fun buildQueue(
        scope: CoroutineScope,
        clock: FakeMonotonicClock,
        admit: (NetworkEgress, NetworkAttemptContext, Job?) -> NetworkGateway.Admission,
        classify: (WaiterNode) -> WaitAdmission,
    ): Pair<GatewayWaitQueue, Mutex> {
        val mutex = Mutex()
        val queue =
            GatewayWaitQueue(
                mutex = mutex,
                scope = scope,
                delayFn = { delay(it) },
                monotonicClock = clock,
                reporter = RecordingDiagnosticReporter(),
                configProvider = { NetworkGatewayConfig() },
                sourceActiveCount = { 0 },
                isAuthFreezeBlocking = { false },
                classify = classify,
                admit = admit,
                releaseLease = {},
                syncFences = {},
                afterTimerLocked = {},
            )
        return queue to mutex
    }

    private fun egress(id: String): NetworkEgress =
        NetworkEgress(
            host = "$id.example",
            credentialGroup = "g:$id",
            trafficClass = NetworkTrafficClass.BatchScan,
            source = NetworkSource.Browse,
            sourceKey = "source-$id",
        )

    private fun context(
        id: String,
        demand: TaskDemand,
    ): NetworkAttemptContext =
        NetworkAttemptContext(
            operationId = id,
            owner = "tests",
            demand = demand,
        )
}
