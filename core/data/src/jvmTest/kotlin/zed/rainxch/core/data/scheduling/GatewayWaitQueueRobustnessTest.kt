package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.scheduling.NetworkAdmissionOutcome
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Suppress("LargeClass", "LongMethod", "MagicNumber", "CyclomaticComplexMethod", "TooGenericExceptionCaught")
class GatewayWaitQueueRobustnessTest {
    @Test
    fun cancelling_caller_after_in_lock_grant_or_onwait_failure_reclaims_lease_and_grants_next_waiter() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val reporter = RecordingDiagnosticReporter()
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway = buildGateway(clock, scope, reporter, NetworkGatewayConfig(globalMaxConcurrent = 1, hostMaxConcurrent = 1))
            try {
                val held = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(businessEgress("h1"), ctx("held"))).lease
                val queuedOnWaitBoom = CompletableDeferred<Unit>()
                val boomJob =
                    async {
                        try {
                            gateway.awaitGrant(
                                egress = businessEgress("h2"),
                                context = ctx("boom"),
                                onWait = {
                                    queuedOnWaitBoom.complete(Unit)
                                    error("onWait boom")
                                },
                                leaseHolderJob = Job(),
                            )
                            null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: IllegalStateException) {
                            e
                        }
                    }
                val boomError = withTimeout(5_000L) { boomJob.await() }
                assertIs<IllegalStateException>(boomError)
                assertEquals(0, gateway.pendingWaiterCountForTest())

                val coilHolderJob = Job()
                val queuedA = CompletableDeferred<Unit>()
                val queuedB = CompletableDeferred<Unit>()
                val jobA =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        gateway.awaitGrant(
                            egress = mediaEgress("cdn.example"),
                            context = ctx("A"),
                            onWait = { queuedA.complete(Unit) },
                            leaseHolderJob = coilHolderJob,
                        )
                    }
                withTimeout(5_000L) { queuedA.await() }
                val grantedB = CompletableDeferred<Unit>()
                val releaseB = CompletableDeferred<Unit>()
                val jobB =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        val out =
                            gateway.awaitGrant(
                                egress = businessEgress("h3"),
                                context = ctx("B"),
                                onWait = { queuedB.complete(Unit) },
                            )
                        val leaseB = assertIs<NetworkGateway.LeaseOutcome.Executed<NetworkGateway.Lease>>(out).value
                        grantedB.complete(Unit)
                        try {
                            releaseB.await()
                        } finally {
                            gateway.release(leaseB)
                        }
                    }
                withTimeout(5_000L) { queuedB.await() }

                // Cancel A's callerJob while its detached Coil leaseHolderJob is still active; pump must skip A and grant B.
                jobA.cancel()
                gateway.release(held)

                withTimeout(5_000L) { grantedB.await() }
                releaseB.complete(Unit)
                jobA.join()
                jobB.join()
                coilHolderJob.cancel()

                assertEquals(0, gateway.ledger.activeDataTotal)
                assertEquals(0, gateway.ledger.activeLeaseCount())
                assertEquals(0, gateway.pendingWaiterCountForTest())
                assertTrue(reporter.events.filterIsInstance<SchedulingFallbackEvent>().none { it.fallbackKind == "LeaseLeakRecovered" })
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun saturated_shared_region_with_aged_batch_never_starves_guaranteed_interactive_ui_waiter() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val config =
                NetworkGatewayConfig(
                    globalMaxConcurrent = 4,
                    hostMaxConcurrent = 4,
                    credentialGroupMaxConcurrent = 4,
                    sourceMaxConcurrent = 4,
                    poolBudgets =
                        mapOf(
                            DataPoolKind.InteractiveUi to PoolBudget(minGuaranteed = 2, maxTotal = 4),
                            DataPoolKind.BatchScan to PoolBudget(minGuaranteed = 1, maxTotal = 4),
                            DataPoolKind.MediaProbe to PoolBudget(minGuaranteed = 0, maxTotal = 4),
                            DataPoolKind.BulkTransfer to PoolBudget(minGuaranteed = 0, maxTotal = 4),
                        ),
                )
            val gateway = buildGateway(clock, scope, RecordingDiagnosticReporter(), config)
            try {
                // Fill BatchScan floor (1) + SharedElasticRegion (1) = 2 BatchScan, plus 2 InteractiveUi = 4/4 physically full.
                val b1 = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(businessEgress("b1"), ctx("b1"))).lease
                val b2 = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(businessEgress("b2"), ctx("b2"))).lease
                val u1 =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(uiEgress("u1"), ctx("u1", TaskDemand.ForegroundNeeded)),
                    ).lease
                val u2 =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(uiEgress("u2"), ctx("u2", TaskDemand.ForegroundNeeded)),
                    ).lease

                val agedQueued = CompletableDeferred<Unit>()
                val agedBatch =
                    async {
                        gateway.withLease(
                            businessEgress("b3"),
                            ctx("b3", TaskDemand.NormalProgress),
                            onWait = { agedQueued.complete(Unit) },
                        ) {
                            "batch"
                        }
                    }
                withTimeout(5_000L) { agedQueued.await() }

                // Advance past aging threshold so b3 ages to ForegroundNeeded and has earlier sequence than uiWaiter.
                clock.advanceMs(DefaultNetworkGateway.AGING_THRESHOLD_MS + 1_000L)

                val uiQueued = CompletableDeferred<Unit>()
                val uiGranted = CompletableDeferred<Unit>()
                val uiWaiter =
                    async {
                        gateway.withLease(
                            egress = uiEgress("u3"),
                            context = ctx("u3", TaskDemand.ForegroundNeeded),
                            onWait = { uiQueued.complete(Unit) },
                            onGranted = { uiGranted.complete(Unit) },
                        ) { "ui-ok" }
                    }
                withTimeout(5_000L) { uiQueued.await() }

                // Release 1 UI slot: total active drops to 3/4, UI active = 1 (< minGuaranteed = 2), SharedElasticRegion still full.
                // Aged BatchScan is tried first and hits "pool:sharedElastic"; pump MUST NOT break and MUST immediately grant uiWaiter!
                gateway.release(u1)
                withTimeout(2_000L) { uiGranted.await() }
                assertEquals(
                    "ui-ok",
                    assertIs<NetworkGateway.LeaseOutcome.Executed<String>>(withTimeout(2_000L) { uiWaiter.await() }).value,
                )

                gateway.release(b1)
                gateway.release(b2)
                gateway.release(u2)
                assertEquals(
                    "batch",
                    assertIs<NetworkGateway.LeaseOutcome.Executed<String>>(withTimeout(2_000L) { agedBatch.await() }).value,
                )
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun shared_host_enforces_symmetric_total_cap_and_ui_floor_regardless_of_media_or_api_arrival_order() =
        runBlocking {
            suspend fun verifyOrder(mediaFirst: Boolean) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val host = "codeberg.org"
                val config =
                    NetworkGatewayConfig(
                        globalMaxConcurrent = 12,
                        hostMaxConcurrent = 3,
                        hostOverrides = mapOf(host to 2),
                        mediaHostMaxConcurrent = 6,
                        requestsPerWindow = 500,
                    )
                val gateway = buildGateway(clock, scope, RecordingDiagnosticReporter(), config)
                try {
                    val activeOnHost = AtomicInteger(0)
                    val peakOnHost = AtomicInteger(0)
                    val uiWaited = AtomicInteger(0)
                    val mediaGate = CompletableDeferred<Unit>()
                    val firstEntered = CompletableDeferred<Unit>()

                    val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
                    if (mediaFirst) {
                        repeat(10) { idx ->
                            jobs +=
                                async(Dispatchers.Default) {
                                    gateway.withLease(mediaEgress(host), ctx("m-$idx", TaskDemand.NormalProgress)) {
                                        val now = activeOnHost.incrementAndGet()
                                        peakOnHost.accumulateAndGet(now, ::maxOf)
                                        firstEntered.complete(Unit)
                                        try {
                                            mediaGate.await()
                                        } finally {
                                            activeOnHost.decrementAndGet()
                                        }
                                    }
                                    Unit
                                }
                        }
                        withTimeout(2_000L) { firstEntered.await() }
                        // Even though 10 avatars arrived first at t=0ms, media only claimed 1 slot, leaving 1 slot for API UI.
                        val uiOutcome =
                            gateway.withLease(
                                egress = uiEgress(host),
                                context = ctx("api-ui", TaskDemand.ForegroundNeeded),
                                onWait = { uiWaited.incrementAndGet() },
                            ) {
                                val now = activeOnHost.incrementAndGet()
                                peakOnHost.accumulateAndGet(now, ::maxOf)
                                try {
                                    delay(15L)
                                } finally {
                                    activeOnHost.decrementAndGet()
                                }
                            }
                        assertIs<NetworkGateway.LeaseOutcome.Executed<Unit>>(uiOutcome)
                        assertEquals(0, uiWaited.get(), "API InteractiveUi must get 0-wait floor when media arrived first")
                        val bgJob =
                            async(Dispatchers.Default) {
                                gateway.withLease(businessEgress(host), ctx("api-bg")) {
                                    val now = activeOnHost.incrementAndGet()
                                    peakOnHost.accumulateAndGet(now, ::maxOf)
                                    try {
                                        delay(10L)
                                    } finally {
                                        activeOnHost.decrementAndGet()
                                    }
                                }
                                Unit
                            }
                        mediaGate.complete(Unit)
                        jobs.awaitAll()
                        bgJob.await()
                    } else {
                        val uiHeld = CompletableDeferred<Unit>()
                        val releaseUi = CompletableDeferred<Unit>()
                        val uiJob =
                            async(Dispatchers.Default) {
                                gateway.withLease(
                                    egress = uiEgress(host),
                                    context = ctx("api-ui", TaskDemand.ForegroundNeeded),
                                    onWait = { uiWaited.incrementAndGet() },
                                ) {
                                    val now = activeOnHost.incrementAndGet()
                                    peakOnHost.accumulateAndGet(now, ::maxOf)
                                    uiHeld.complete(Unit)
                                    try {
                                        releaseUi.await()
                                    } finally {
                                        activeOnHost.decrementAndGet()
                                    }
                                }
                                Unit
                            }
                        withTimeout(2_000L) { uiHeld.await() }
                        val bgJob =
                            async(Dispatchers.Default) {
                                gateway.withLease(businessEgress(host), ctx("api-bg")) {
                                    val now = activeOnHost.incrementAndGet()
                                    peakOnHost.accumulateAndGet(now, ::maxOf)
                                    try {
                                        delay(10L)
                                    } finally {
                                        activeOnHost.decrementAndGet()
                                    }
                                }
                                Unit
                            }
                        repeat(10) { idx ->
                            jobs +=
                                async(Dispatchers.Default) {
                                    gateway.withLease(mediaEgress(host), ctx("m-$idx", TaskDemand.NormalProgress)) {
                                        val now = activeOnHost.incrementAndGet()
                                        peakOnHost.accumulateAndGet(now, ::maxOf)
                                        try {
                                            delay(5L)
                                        } finally {
                                            activeOnHost.decrementAndGet()
                                        }
                                    }
                                    Unit
                                }
                        }
                        releaseUi.complete(Unit)
                        uiJob.await()
                        bgJob.await()
                        jobs.awaitAll()
                        assertEquals(0, uiWaited.get(), "API InteractiveUi must get 0-wait when arriving first")
                    }
                    assertTrue(peakOnHost.get() <= 2, "Shared host $host cap=2 violated (mediaFirst=$mediaFirst): peak=${peakOnHost.get()}")
                    assertEquals(0, gateway.channelSnapshot(host).hardFailures)
                } finally {
                    scope.cancel()
                }
            }
            verifyOrder(mediaFirst = true)
            verifyOrder(mediaFirst = false)
        }

    @Test
    fun concurrent_cancellation_storm_across_200_rounds_has_zero_leaks_and_zero_lease_leak_recovered() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val reporter = RecordingDiagnosticReporter()
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway =
                buildGateway(
                    clock = clock,
                    scope = scope,
                    reporter = reporter,
                    config = NetworkGatewayConfig(globalMaxConcurrent = 2, hostMaxConcurrent = 2, requestsPerWindow = 10_000),
                )
            val rng = Random(42)
            try {
                repeat(200) { round ->
                    val completedSurviving = AtomicInteger(0)
                    val expectedSurviving = AtomicInteger(0)
                    val jobs =
                        (0 until 64).map { idx ->
                            val shouldCancel = idx % 2 == 0
                            val throwOnWait = idx == 63 || idx == 31
                            val useDetachedJob = idx % 4 == 0
                            if (!shouldCancel && !throwOnWait) expectedSurviving.incrementAndGet()
                            val detachedHolder = if (useDetachedJob) Job() else null
                            val job =
                                launch(Dispatchers.Default) {
                                    try {
                                        if (detachedHolder != null) {
                                            val outcome =
                                                try {
                                                    gateway.awaitGrant(
                                                        egress = mediaEgress("storm-${idx % 3}.test"),
                                                        context = ctx("r$round-$idx"),
                                                        leaseHolderJob = detachedHolder,
                                                    )
                                                } catch (t: Throwable) {
                                                    detachedHolder.cancel()
                                                    throw t
                                                }
                                            if (outcome is NetworkGateway.LeaseOutcome.Executed) {
                                                try {
                                                    if (idx % 8 == 0) delay(1L) else yield()
                                                } finally {
                                                    gateway.release(outcome.value)
                                                    detachedHolder.cancel()
                                                }
                                            } else {
                                                detachedHolder.cancel()
                                            }
                                        } else {
                                            gateway.withLease(
                                                egress = businessEgress("storm-${idx % 3}.test"),
                                                context = ctx("r$round-$idx"),
                                                onWait = { if (throwOnWait) error("onWait-error") },
                                            ) {
                                                if (idx % 7 == 0) delay(1L) else yield()
                                            }
                                        }
                                        if (!shouldCancel && !throwOnWait) completedSurviving.incrementAndGet()
                                    } catch (_: CancellationException) {
                                        // expected for cancelled tasks
                                    } catch (_: IllegalStateException) {
                                        // expected for onWait-error tasks
                                    }
                                }
                            job to shouldCancel
                        }
                    jobs.forEach { (job, shouldCancel) ->
                        if (shouldCancel) {
                            if (rng.nextInt(16) == 0) delay(1L) else yield()
                            job.cancel()
                        }
                    }
                    jobs.forEach { (job, _) -> job.join() }
                    assertEquals(expectedSurviving.get(), completedSurviving.get(), "Round $round dropped surviving task")
                }
                assertEquals(0, gateway.ledger.activeDataTotal)
                assertEquals(0, gateway.ledger.activeLeaseCount())
                assertEquals(0, gateway.pendingWaiterCountForTest())
                assertTrue(
                    reporter.events.filterIsInstance<SchedulingFallbackEvent>().none { it.fallbackKind == "LeaseLeakRecovered" },
                    "Zero LeaseLeakRecovered allowed during storm",
                )
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun request_window_refusals_emit_zero_snapshot_pulses_and_wait_signal_uses_debug_severity_once() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val reporter = RecordingDiagnosticReporter()
            val gateway =
                buildGateway(
                    clock = clock,
                    scope = null,
                    reporter = reporter,
                    config =
                        NetworkGatewayConfig(
                            globalMaxConcurrent = 2,
                            hostMaxConcurrent = 2,
                            requestsPerWindow = 1,
                            requestWindowMs = 60_000L,
                        ),
                )
            val target = businessEgress("window.test")
            val first = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(target, ctx("w0"))).lease
            gateway.release(first)

            val nonZeroPulses = CopyOnWriteArrayList<Map<String, Int>>()
            val watcher =
                launch(Dispatchers.Default) {
                    gateway.ledger.sourceKeyActiveFlow().collect { snap ->
                        if (snap.values.any { it > 0 }) nonZeroPulses += snap
                    }
                }
            try {
                delay(20L)
                nonZeroPulses.clear()
                repeat(10) { i ->
                    val defer = assertIs<NetworkGateway.Admission.DeferUntil>(gateway.admit(target, ctx("w-${i + 1}")))
                    assertEquals(61_000L, defer.monotonicAtMs)
                }
                delay(20L)
                assertTrue(nonZeroPulses.isEmpty(), "Read-only window refusals must emit 0 non-zero snapshot pulses: $nonZeroPulses")
            } finally {
                watcher.cancel()
            }

            // Verify WaitSignal is reported as DEBUG (not WARN) and only once on initial enqueue.
            val waitReporter = RecordingDiagnosticReporter()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val waitGw =
                buildGateway(
                    clock,
                    scope,
                    waitReporter,
                    NetworkGatewayConfig(globalMaxConcurrent = 1, hostMaxConcurrent = 1, requestsPerWindow = 100),
                )
            try {
                val held = assertIs<NetworkGateway.Admission.Grant>(waitGw.admit(businessEgress("busy.test"), ctx("hold"))).lease
                val queued = CompletableDeferred<Unit>()
                val waiter =
                    async {
                        waitGw.withLease(businessEgress("busy.test"), ctx("queued-op"), onWait = { queued.complete(Unit) }) { "done" }
                    }
                withTimeout(2_000L) { queued.await() }
                // Multiple pumps while still blocked must NOT emit duplicate WaitSignal events.
                waitGw.mutex.withLock {
                    waitGw.wakeNextWaitersLocked()
                    waitGw.wakeNextWaitersLocked()
                }
                val waitEvents =
                    waitReporter.events
                        .filterIsInstance<NetworkAdmissionOutcome>()
                        .filter { it.operationId == "queued-op" && it.decision == "waitSignal" }
                assertEquals(1, waitEvents.size, "WaitSignal must be emitted exactly once on enqueue")
                assertEquals(DiagnosticSeverity.DEBUG, waitEvents.single().severity)

                waitGw.release(held)
                assertEquals("done", assertIs<NetworkGateway.LeaseOutcome.Executed<String>>(withTimeout(2_000L) { waiter.await() }).value)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun queued_second_waiter_receives_immediate_switch_hop_and_single_diagnostic_when_pool_is_full() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val reporter = RecordingDiagnosticReporter()
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway =
                buildGateway(
                    clock = clock,
                    scope = scope,
                    reporter = reporter,
                    config = NetworkGatewayConfig(globalMaxConcurrent = 1, hostMaxConcurrent = 1, requestsPerWindow = 100),
                )
            try {
                val hostA = businessEgress("host-a.test")
                val hostB = businessEgress("host-b.test")
                val heldA = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(hostA, ctx("hold-a"))).lease

                val queuedA = CompletableDeferred<Unit>()
                val waiterA =
                    async {
                        gateway.withLease(hostA, ctx("wait-a"), onWait = { queuedA.complete(Unit) }) { "a-done" }
                    }
                withTimeout(2_000L) { queuedA.await() }

                val queuedB = CompletableDeferred<Unit>()
                val ctxB =
                    NetworkAttemptContext(
                        operationId = "wait-b",
                        owner = "tests",
                        demand = TaskDemand.NormalProgress,
                        hasNextHop = true,
                    )
                val waiterB =
                    async {
                        gateway.withLease(hostB, ctxB, onWait = { queuedB.complete(Unit) }) { "b-done" }
                    }
                withTimeout(2_000L) { queuedB.await() }

                // Trip hostB into Suspended while the sole global slot is still occupied by hostA.
                repeat(3) { idx ->
                    gateway.reportSignal(
                        egress = hostB,
                        signal = AdapterSignal.HardFail("err-$idx", isConnectivityError = false),
                        context = ctx("trip-$idx"),
                    )
                }

                // Waiter B (2nd in queue, readyAtMs == null) must immediately receive SwitchHop without waiting for hostA.
                val outcomeB = withTimeout(2_000L) { waiterB.await() }
                val refusedB = assertIs<NetworkGateway.LeaseOutcome.Refused>(outcomeB)
                val switchHop = assertIs<NetworkGateway.Admission.SwitchHop>(refusedB.admission)
                assertEquals("channelSuspended", switchHop.reason)

                val switchEvents =
                    reporter.events
                        .filterIsInstance<NetworkAdmissionOutcome>()
                        .filter { it.operationId == "wait-b" && it.decision == "switchHop" }
                assertEquals(1, switchEvents.size, "Swept SwitchHop waiter must emit exactly 1 switchHop diagnostic event")
                assertEquals(DiagnosticSeverity.WARN, switchEvents.single().severity)

                gateway.release(heldA)
                assertEquals(
                    "a-done",
                    assertIs<NetworkGateway.LeaseOutcome.Executed<String>>(withTimeout(2_000L) { waiterA.await() }).value,
                )
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun three_downloads_from_a_new_host_run_at_once_and_a_page_of_that_host_still_gets_through() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val gateway =
                buildGateway(
                    clock = FakeMonotonicClock(initialMonotonicMs = 1_000L),
                    scope = scope,
                    reporter = RecordingDiagnosticReporter(),
                    config = NetworkGatewayConfig(),
                )
            try {
                val running =
                    (1..3).map { index ->
                        assertIs<NetworkGateway.Admission.Grant>(gateway.admit(downloadEgress("forge.test"), ctx("download-$index"))).lease
                    }
                assertEquals(ChannelGate.HealthState.Cautious, gateway.channelSnapshot("forge.test").state)
                val page = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(uiEgress("forge.test"), ctx("page"))).lease

                val queued = CompletableDeferred<Unit>()
                val fourth =
                    async {
                        gateway.withLease(downloadEgress("forge.test"), ctx("fourth"), onWait = { queued.complete(Unit) }) { "done" }
                    }
                withTimeout(5_000L) { queued.await() }

                gateway.release(running.first())
                assertEquals("done", assertIs<NetworkGateway.LeaseOutcome.Executed<String>>(withTimeout(5_000L) { fourth.await() }).value)

                (running.drop(1) + page).forEach { gateway.release(it) }
                assertEquals(0, gateway.ledger.activeDataTotal)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun a_download_from_a_suspended_host_is_still_refused() =
        runBlocking {
            val gateway =
                buildGateway(
                    clock = FakeMonotonicClock(initialMonotonicMs = 1_000L),
                    scope = null,
                    reporter = RecordingDiagnosticReporter(),
                    config = NetworkGatewayConfig(),
                )
            repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) { index ->
                gateway.reportSignal(
                    egress = downloadEgress("cdn.test"),
                    signal = AdapterSignal.HardFail("http502", isConnectivityError = false),
                    context = ctx("trip-$index"),
                )
            }

            val refused = assertIs<NetworkGateway.Admission.FailFast>(gateway.admit(downloadEgress("cdn.test"), ctx("download")))
            assertEquals("channelSuspended", refused.reason)
        }

    @Test
    fun a_waiting_download_outlasts_the_limit_that_ends_other_requests() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway =
                buildGateway(
                    clock = clock,
                    scope = scope,
                    reporter = RecordingDiagnosticReporter(),
                    config = NetworkGatewayConfig(globalMaxConcurrent = 1, hostMaxConcurrent = 1),
                )
            try {
                val held = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(downloadEgress("cdn.test"), ctx("first"))).lease
                val downloadQueued = CompletableDeferred<Unit>()
                val download =
                    async {
                        gateway.withLease(
                            downloadEgress("cdn.test"),
                            ctx("second"),
                            onWait = { downloadQueued.complete(Unit) },
                        ) { "done" }
                    }
                val scanQueued = CompletableDeferred<Unit>()
                val scan =
                    async {
                        gateway.withLease(businessEgress("cdn.test"), ctx("scan"), onWait = { scanQueued.complete(Unit) }) { "scan" }
                    }
                withTimeout(5_000L) {
                    downloadQueued.await()
                    scanQueued.await()
                }

                clock.advanceMs(600_000L)
                gateway.reevaluateWaiters()

                val refused = assertIs<NetworkGateway.LeaseOutcome.Refused>(withTimeout(5_000L) { scan.await() })
                assertEquals("queueWaitTimeout", assertIs<NetworkGateway.Admission.FailFast>(refused.admission).reason)
                assertEquals(1, gateway.pendingWaiterCountForTest())

                gateway.release(held)
                assertEquals("done", assertIs<NetworkGateway.LeaseOutcome.Executed<String>>(withTimeout(5_000L) { download.await() }).value)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun cancelling_a_waiting_download_ends_its_wait() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val gateway =
                buildGateway(
                    clock = FakeMonotonicClock(initialMonotonicMs = 1_000L),
                    scope = scope,
                    reporter = RecordingDiagnosticReporter(),
                    config = NetworkGatewayConfig(globalMaxConcurrent = 1, hostMaxConcurrent = 1),
                )
            try {
                val held = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(downloadEgress("cdn.test"), ctx("first"))).lease
                val queued = CompletableDeferred<Unit>()
                val waiting =
                    launch {
                        gateway.withLease<Unit>(downloadEgress("cdn.test"), ctx("second"), onWait = { queued.complete(Unit) }) {
                            error("must not run after the cancel")
                        }
                    }
                withTimeout(5_000L) { queued.await() }

                waiting.cancel()
                withTimeout(5_000L) { waiting.join() }

                assertEquals(0, gateway.pendingWaiterCountForTest())
                gateway.release(held)
                assertEquals(0, gateway.ledger.activeDataTotal)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun a_waiter_held_back_by_the_request_window_outlasts_a_second_look_at_the_queue() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway =
                buildGateway(
                    clock = clock,
                    scope = scope,
                    reporter = RecordingDiagnosticReporter(),
                    config = NetworkGatewayConfig(requestsPerWindow = 1, requestWindowMs = 60_000L),
                    delayFn = { awaitCancellation() },
                )
            try {
                gateway.release(assertIs<NetworkGateway.Admission.Grant>(gateway.admit(businessEgress("h1"), ctx("first"))).lease)
                val queued = CompletableDeferred<Unit>()
                val waiter =
                    async {
                        gateway.withLease(businessEgress("h1"), ctx("second"), onWait = { queued.complete(Unit) }) { "done" }
                    }
                withTimeout(5_000L) { queued.await() }

                clock.advanceMs(40_000L)
                gateway.reevaluateWaiters()
                assertEquals(1, gateway.pendingWaiterCountForTest(), "the wait for the window must not count as a stall")

                clock.advanceMs(20_000L)
                gateway.mutex.withLock { gateway.wakeNextWaitersLocked() }
                assertEquals("done", assertIs<NetworkGateway.LeaseOutcome.Executed<String>>(withTimeout(5_000L) { waiter.await() }).value)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun a_deferred_waiter_that_is_due_but_still_blocked_does_not_arm_the_timer_every_millisecond() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val delays = CopyOnWriteArrayList<Long>()
            val gateway =
                buildGateway(
                    clock = clock,
                    scope = scope,
                    reporter = RecordingDiagnosticReporter(),
                    config =
                        NetworkGatewayConfig(
                            globalMaxConcurrent = 1,
                            hostMaxConcurrent = 1,
                            requestsPerWindow = 1,
                            requestWindowMs = 60_000L,
                        ),
                    delayFn = { durationMs ->
                        delays += durationMs
                        awaitCancellation()
                    },
                )
            try {
                val held = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(businessEgress("h1"), ctx("held"))).lease
                val queued = CompletableDeferred<Unit>()
                val waiter =
                    async {
                        gateway.withLease(businessEgress("h1"), ctx("deferred"), onWait = { queued.complete(Unit) }) { "done" }
                    }
                withTimeout(5_000L) { queued.await() }
                assertEquals(listOf(60_000L), delays)

                delays.clear()
                clock.advanceMs(60_000L)
                gateway.mutex.withLock { gateway.wakeNextWaitersLocked() }

                assertEquals(listOf(DefaultNetworkGateway.BUSINESS_QUEUE_WAIT_TIMEOUT_MS), delays)
                gateway.release(held)
                assertEquals("done", assertIs<NetworkGateway.LeaseOutcome.Executed<String>>(withTimeout(5_000L) { waiter.await() }).value)
            } finally {
                scope.cancel()
            }
        }

    private fun buildGateway(
        clock: FakeMonotonicClock,
        scope: CoroutineScope?,
        reporter: RecordingDiagnosticReporter,
        config: NetworkGatewayConfig,
        delayFn: suspend (Long) -> Unit = { durationMs -> delay(durationMs) },
    ): DefaultNetworkGateway {
        val credentials = CredentialGenerationTracker(FakeTokenStore("gho_tok"), FakeHostTokenRepository())
        return DefaultNetworkGateway(
            cooldownSource = DefaultEgressCooldownSource(FakeRateLimitRepository(), credentials, clock),
            monotonicClock = clock,
            reporter = reporter,
            scope = scope,
            initialConfig = config,
            delayFn = delayFn,
        )
    }

    private fun businessEgress(host: String): NetworkEgress =
        NetworkEgress(
            host = host,
            credentialGroup = "g:$host",
            trafficClass = NetworkTrafficClass.BatchScan,
            source = NetworkSource.Browse,
            sourceKey = "src:$host",
        )

    private fun downloadEgress(host: String): NetworkEgress =
        NetworkEgress(
            host = host,
            credentialGroup = "download:$host",
            trafficClass = NetworkTrafficClass.BulkTransfer,
            source = NetworkSource.Details,
            sourceKey = host,
        )

    private fun uiEgress(host: String): NetworkEgress =
        NetworkEgress(
            host = host,
            credentialGroup = "g:$host",
            trafficClass = NetworkTrafficClass.InteractiveUi,
            source = NetworkSource.Details,
            sourceKey = "src:$host",
        )

    private fun mediaEgress(host: String): NetworkEgress =
        NetworkEgress(
            host = host,
            credentialGroup = "media:$host",
            trafficClass = NetworkTrafficClass.MediaProbe,
            source = NetworkSource.Browse,
            sourceKey = "media:$host",
        )

    private fun ctx(
        id: String,
        demand: TaskDemand = TaskDemand.NormalProgress,
    ): NetworkAttemptContext =
        NetworkAttemptContext(
            operationId = id,
            owner = "tests",
            demand = demand,
        )
}
