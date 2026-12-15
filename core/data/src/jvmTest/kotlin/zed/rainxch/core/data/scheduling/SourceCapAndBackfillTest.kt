package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.network.BackendRateLimitTracker
import zed.rainxch.core.data.repository.NoopLogger
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.scheduling.DynamicSourceProfile
import zed.rainxch.core.domain.scheduling.DynamicSourceRegistrationResult
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.UpdateSummary
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Source caps, fair backfill, and the gateway wait queue that replaced WindowExecutionGate.
// Queue selection, watermark shedding, source fairness, and timeouts are exercised through
// DefaultNetworkGateway's admission surface (withLease / admit / reevaluateWaiters) and its
// documented queue configuration (maxQueueCapacity / spareShedWatermark).
@Suppress("LargeClass", "LongMethod")
class SourceCapAndBackfillTest {
    @AfterTest
    fun tearDown() {
        BackendRateLimitTracker.resetForTest()
    }

    @Test
    fun test_a_single_source_cap_enforced_in_cautious_and_normal_under_high_global_cap() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 10_000L)
            val credentials = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
            val gateway =
                DefaultNetworkGateway(
                    cooldownSource = DefaultEgressCooldownSource(FakeRateLimitRepository(), credentials, clock),
                    monotonicClock = clock,
                    initialConfig =
                        NetworkGatewayConfig(
                            globalMaxConcurrent = 32,
                            hostMaxConcurrent = 3,
                            credentialGroupMaxConcurrent = 32,
                            trafficClassMaxConcurrent = 32,
                            sourceMaxConcurrent = 3,
                            requestsPerWindow = 500,
                            poolBudgets =
                                mapOf(
                                    DataPoolKind.InteractiveUi to PoolBudget(4, 32),
                                    DataPoolKind.MediaProbe to PoolBudget(2, 32),
                                    DataPoolKind.BulkTransfer to PoolBudget(1, 32),
                                    DataPoolKind.BatchScan to PoolBudget(2, 32),
                                ),
                        ),
                )
            val targetHost = "api.github.com"
            val egress =
                NetworkEgress(
                    host = targetHost,
                    credentialGroup = "github:auth",
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    source = NetworkSource.Browse,
                    sourceKey = targetHost,
                )

            gateway.reportSignal(egress, AdapterSignal.HardFail("transient", isConnectivityError = false))
            assertEquals(ChannelGate.HealthState.Cautious, gateway.channelSnapshot(targetHost).state)
            assertEquals(1, runConcurrentBurst(gateway, egress, totalRequests = 12, holdMs = 15L))

            repeat(ChannelGate.CLEAN_SUCCESSES_FOR_NORMAL) {
                gateway.reportSignal(egress, AdapterSignal.Ok)
            }
            assertEquals(ChannelGate.HealthState.Normal, gateway.channelSnapshot(targetHost).state)

            val normalPeak = runConcurrentBurst(gateway, egress, totalRequests = 30, holdMs = 20L)
            assertTrue(normalPeak in 2..3, "Normal single-source concurrency must stay <= 3 with global cap 32, got $normalPeak")
        }

    @Test
    fun test_b_real_update_tasks_and_gateway_backfill_200_targets_under_concurrency_stress() {
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 10_000L)
            val reporter = RecordingDiagnosticReporter()
            val gateway = buildBackfillGateway(clock, reporter)
            val targets = buildBackfillTargets()
            assertEquals(200, targets.size)

            val hostByPackage = targets.associate { it.packageName to (it.sourceHost ?: "api.github.com") }
            val metrics = BackfillMetrics()
            val stressError = AtomicReference<Throwable?>(null)
            val workScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val updateTasks =
                    UpdateTasksImpl(
                        scope = workScope,
                        checker = realGatewayChecker(gateway, hostByPackage, metrics),
                        enabledPackages = { targets },
                        logger = NoopLogger,
                        monotonicClock = clock,
                        gateway = gateway,
                        reporter = reporter,
                        inFlightCap = 16,
                        zeroProgressTimeoutMs = 25_000L,
                    )
                val stressJob = launchGatewayMutationStress(workScope, gateway, stressError)
                val outcome =
                    try {
                        withTimeout(25_000L) {
                            updateTasks.checkAll(demand = TaskDemand.NormalProgress, userInitiated = false).await()
                        }
                    } finally {
                        stressJob.cancel()
                    }

                assertNull(stressError.get(), "Concurrent gateway mutations must not race: ${stressError.get()}")
                val summary = assertIs<TaskOutcome.Completed<UpdateSummary>>(outcome).value
                assertEquals(200, summary.results.size)
                assertEquals(190, summary.completed)
                assertEquals(10, summary.failed)
                assertBackfillAssertions(metrics)
            } finally {
                workScope.cancel()
            }
        }
    }

    @Test
    fun test_b_bounded_queue_sheds_spare_at_high_watermark_and_rejects_at_hard_cap_with_diagnostics() =
        runBlocking {
            val reporter = RecordingDiagnosticReporter()
            val clock = FakeMonotonicClock(initialMonotonicMs = 10_000L)
            val gateway =
                DefaultNetworkGateway(
                    cooldownSource =
                        DefaultEgressCooldownSource(
                            FakeRateLimitRepository(),
                            CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository()),
                            clock,
                        ),
                    monotonicClock = clock,
                    reporter = reporter,
                    initialConfig =
                        NetworkGatewayConfig(
                            globalMaxConcurrent = 1,
                            hostMaxConcurrent = 1,
                            credentialGroupMaxConcurrent = 1,
                            trafficClassMaxConcurrent = 1,
                            sourceMaxConcurrent = 1,
                            maxQueueCapacity = 8,
                            spareShedWatermark = 0.75,
                            requestsPerWindow = 500,
                        ),
                )
            val egress =
                NetworkEgress(
                    host = "queue.test",
                    credentialGroup = "cg:queue",
                    trafficClass = NetworkTrafficClass.BatchScan,
                    source = NetworkSource.UpdateCheck,
                    sourceKey = "queue.test",
                )
            // Spare/prefetch waiters only reach the queue on a healthy channel; the queue is what sheds them.
            repeat(ChannelGate.CLEAN_SUCCESSES_FOR_NORMAL) { gateway.reportSignal(egress, AdapterSignal.Ok) }
            assertEquals(ChannelGate.HealthState.Normal, gateway.channelSnapshot("queue.test").state)

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val waiterJobs = mutableListOf<Job>()
            val waiterEntered = AtomicInteger(0)
            val holderStarted = CompletableDeferred<Unit>()
            val releaseHolder = CompletableDeferred<Unit>()
            var holderJob: Job? = null
            try {
                holderJob =
                    scope.launch {
                        gateway.withLease<Unit>(egress, gatewayContext("holder")) {
                            holderStarted.complete(Unit)
                            releaseHolder.await()
                        }
                    }
                withTimeout(2_000L) { holderStarted.await() }

                suspend fun enqueueForeground(id: Int) {
                    val queued = CompletableDeferred<Unit>()
                    waiterJobs +=
                        scope.launch {
                            gateway.withLease<Unit>(
                                egress = egress,
                                context = gatewayContext("fg-$id"),
                                onWait = { queued.complete(Unit) },
                            ) {
                                waiterEntered.incrementAndGet()
                            }
                        }
                    withTimeout(2_000L) { queued.await() }
                }

                repeat(6) { idx -> enqueueForeground(idx) }

                val spareOutcome =
                    gateway.withLease<Unit>(
                        egress = egress,
                        context = gatewayContext("spare-1", TaskDemand.SpareCapacityOnly),
                    ) {
                        error("a shed spare waiter must never run")
                    }
                val spareAdmission = assertIs<NetworkGateway.Admission.FailFast>(spareOutcome.refusedAdmission())
                assertEquals(FailureCode.ResourceStuck, spareAdmission.code)
                assertEquals("queueWatermarkShed", spareAdmission.reason)

                enqueueForeground(6)
                enqueueForeground(7)

                val overflowOutcome =
                    gateway.withLease<Unit>(
                        egress = egress,
                        context = gatewayContext("fg-overflow"),
                    ) {
                        error("a queue-full waiter must never run")
                    }
                val overflowAdmission = assertIs<NetworkGateway.Admission.FailFast>(overflowOutcome.refusedAdmission())
                assertEquals(FailureCode.ResourceStuck, overflowAdmission.code)
                assertEquals("queueCapacitySaturated", overflowAdmission.reason)

                assertEquals(0, waiterEntered.get(), "No queued waiter may run while the only slot is held")
                val fallbacks = reporter.events.filterIsInstance<SchedulingFallbackEvent>()
                assertTrue(fallbacks.any { it.fallbackKind == "QueueWatermarkShed" && it.severity == DiagnosticSeverity.WARN })
                assertTrue(fallbacks.any { it.fallbackKind == "QueueCapacitySaturated" && it.severity == DiagnosticSeverity.ERROR })
            } finally {
                waiterJobs.forEach { it.cancel() }
                withTimeoutOrNull(5_000L) { waiterJobs.forEach { it.join() } }
                releaseHolder.complete(Unit)
                withTimeoutOrNull(2_000L) { holderJob?.join() }
                scope.cancel()
            }
        }

    @Test
    fun test_cautious_single_slot_prioritizes_interactive_ui_over_batch_scan() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 10_000L)
            val gateway =
                DefaultNetworkGateway(
                    cooldownSource =
                        DefaultEgressCooldownSource(
                            FakeRateLimitRepository(),
                            CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository()),
                            clock,
                        ),
                    monotonicClock = clock,
                    initialConfig =
                        NetworkGatewayConfig(
                            globalMaxConcurrent = 2,
                            hostMaxConcurrent = 2,
                            credentialGroupMaxConcurrent = 2,
                            trafficClassMaxConcurrent = 2,
                            sourceMaxConcurrent = 2,
                            requestsPerWindow = 500,
                        ),
                )
            val host = "api.github.com"
            val credentialGroup = "github:auth"

            fun egressFor(trafficClass: NetworkTrafficClass) =
                NetworkEgress(
                    host = host,
                    credentialGroup = credentialGroup,
                    trafficClass = trafficClass,
                    source = NetworkSource.Browse,
                    sourceKey = host,
                )
            val interactiveEgress = egressFor(NetworkTrafficClass.InteractiveUi)
            val batchEgress = egressFor(NetworkTrafficClass.BatchScan)
            // Cold host is Cautious, which pins the whole source to a single slot.
            assertEquals(ChannelGate.HealthState.Cautious, gateway.channelSnapshot(host).state)

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val acquired = Channel<String>(Channel.UNLIMITED)
            val waiterJobs = mutableListOf<Job>()
            try {
                val holderStarted = CompletableDeferred<Unit>()
                val releaseHolder = CompletableDeferred<Unit>()
                val holderJob =
                    scope.launch {
                        gateway.withLease<Unit>(interactiveEgress, gatewayContext("holder")) {
                            holderStarted.complete(Unit)
                            releaseHolder.await()
                        }
                    }
                withTimeout(2_000L) { holderStarted.await() }

                suspend fun enqueue(
                    name: String,
                    egress: NetworkEgress,
                    demand: TaskDemand,
                ) {
                    val queued = CompletableDeferred<Unit>()
                    waiterJobs +=
                        scope.launch {
                            gateway.withLease<Unit>(
                                egress = egress,
                                context = gatewayContext(name, demand),
                                onWait = { queued.complete(Unit) },
                            ) {
                                acquired.send(name)
                            }
                        }
                    withTimeout(2_000L) { queued.await() }
                }

                enqueue("batch-1", batchEgress, TaskDemand.NormalProgress)

                // Prefetch-source waiters are refused outright on a cautious channel instead of queueing.
                val prefetchEgress = batchEgress.copy(source = NetworkSource.Prefetch)
                val spareOutcome =
                    gateway.withLease<Unit>(
                        egress = prefetchEgress,
                        context = gatewayContext("spare-1", TaskDemand.SpareCapacityOnly),
                    ) {
                        error("a prefetch waiter must not run on a cautious channel")
                    }
                val spareAdmission = assertIs<NetworkGateway.Admission.FailFast>(spareOutcome.refusedAdmission())
                assertEquals(FailureCode.NetworkUnreachable, spareAdmission.code)
                assertEquals("prefetchBlockedInDegradedChannel", spareAdmission.reason)

                enqueue("batch-2", batchEgress, TaskDemand.NormalProgress)
                enqueue("ui-foreground", interactiveEgress, TaskDemand.ForegroundNeeded)

                assertNull(
                    withTimeoutOrNull(100L) { acquired.receive() },
                    "No queued waiter may start while the cautious slot is held",
                )

                releaseHolder.complete(Unit)
                withTimeout(2_000L) { holderJob.join() }
                val order = List(3) { withTimeout(2_000L) { acquired.receive() } }
                assertEquals(listOf("ui-foreground", "batch-1", "batch-2"), order)
                withTimeout(2_000L) { waiterJobs.forEach { it.join() } }
            } finally {
                waiterJobs.forEach { it.cancel() }
                scope.cancel()
            }
        }

    @Test
    fun test_source_fair_queue_serves_unsaturated_source_while_saturated_source_waits() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 10_000L)
            val gateway =
                DefaultNetworkGateway(
                    cooldownSource =
                        DefaultEgressCooldownSource(
                            FakeRateLimitRepository(),
                            CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository()),
                            clock,
                        ),
                    monotonicClock = clock,
                    initialConfig =
                        NetworkGatewayConfig(
                            globalMaxConcurrent = 2,
                            hostMaxConcurrent = 2,
                            credentialGroupMaxConcurrent = 2,
                            trafficClassMaxConcurrent = 2,
                            sourceMaxConcurrent = 2,
                            sourceKeyOverrides = mapOf("api.github.com" to 1),
                            requestsPerWindow = 500,
                        ),
                )
            val egressA =
                NetworkEgress(
                    host = "api.github.com",
                    credentialGroup = "cg:a",
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    source = NetworkSource.Browse,
                    sourceKey = "api.github.com",
                )
            val egressB =
                NetworkEgress(
                    host = "codeberg.org",
                    credentialGroup = "cg:b",
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    source = NetworkSource.Browse,
                    sourceKey = "codeberg.org",
                )
            listOf(egressA, egressB).forEach { egress ->
                repeat(ChannelGate.CLEAN_SUCCESSES_FOR_NORMAL) { gateway.reportSignal(egress, AdapterSignal.Ok) }
                assertEquals(ChannelGate.HealthState.Normal, gateway.channelSnapshot(egress.host).state)
            }
            assertEquals(1, gateway.effectiveCapForSource("api.github.com", "api.github.com"))
            assertEquals(2, gateway.effectiveCapForSource("codeberg.org", "codeberg.org"))

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val acquired = Channel<String>(Channel.UNLIMITED)
            val holderAStarted = CompletableDeferred<Unit>()
            val releaseA = CompletableDeferred<Unit>()
            val holderBStarted = CompletableDeferred<Unit>()
            val releaseB = CompletableDeferred<Unit>()
            try {
                val holderA =
                    scope.launch {
                        gateway.withLease<Unit>(egressA, gatewayContext("holder-A")) {
                            holderAStarted.complete(Unit)
                            releaseA.await()
                        }
                    }
                val holderB =
                    scope.launch {
                        gateway.withLease<Unit>(egressB, gatewayContext("holder-B")) {
                            holderBStarted.complete(Unit)
                            releaseB.await()
                        }
                    }
                withTimeout(2_000L) {
                    holderAStarted.await()
                    holderBStarted.await()
                }

                val aQueued = CompletableDeferred<Unit>()
                val bQueued = CompletableDeferred<Unit>()
                val aWaiter =
                    scope.launch {
                        gateway.withLease<Unit>(
                            egress = egressA,
                            context = gatewayContext("A-waiter"),
                            onWait = { aQueued.complete(Unit) },
                        ) {
                            acquired.send("A")
                        }
                    }
                withTimeout(2_000L) { aQueued.await() }
                val bWaiter =
                    scope.launch {
                        gateway.withLease<Unit>(
                            egress = egressB,
                            context = gatewayContext("B-waiter"),
                            onWait = { bQueued.complete(Unit) },
                        ) {
                            acquired.send("B")
                        }
                    }
                withTimeout(2_000L) { bQueued.await() }

                // Global slots are full (one A + one B) and both waiters are queued. Source A is pinned at
                // its cap, so its older waiter must not head-of-line block the unsaturated source B.
                releaseB.complete(Unit)
                assertEquals("B", withTimeout(2_000L) { acquired.receive() })
                assertNull(
                    withTimeoutOrNull(100L) { acquired.receive() },
                    "The saturated source A must stay parked",
                )
                releaseA.complete(Unit)
                assertEquals("A", withTimeout(2_000L) { acquired.receive() })
                withTimeout(2_000L) {
                    holderA.join()
                    holderB.join()
                    aWaiter.join()
                    bWaiter.join()
                }
            } finally {
                releaseA.complete(Unit)
                releaseB.complete(Unit)
                scope.cancel()
            }
        }

    @Test
    fun test_queue_wait_times_out_as_resource_stuck_after_30s_for_non_github_source() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 10_000L)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val gateway =
                    DefaultNetworkGateway(
                        cooldownSource =
                            DefaultEgressCooldownSource(
                                FakeRateLimitRepository(),
                                CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository()),
                                clock,
                            ),
                        monotonicClock = clock,
                        scope = scope,
                        initialConfig =
                            NetworkGatewayConfig(
                                globalMaxConcurrent = 1,
                                hostMaxConcurrent = 1,
                                credentialGroupMaxConcurrent = 1,
                                trafficClassMaxConcurrent = 1,
                                sourceMaxConcurrent = 1,
                                requestsPerWindow = 500,
                            ),
                        // Park the scheduled timeout timer; the test advances the monotonic clock and
                        // re-evaluates waiters itself instead of sleeping 30 real seconds.
                        delayFn = { awaitCancellation() },
                    )
                val egress =
                    NetworkEgress(
                        host = "slow.test",
                        credentialGroup = "cg:slow",
                        trafficClass = NetworkTrafficClass.BatchScan,
                        source = NetworkSource.UpdateCheck,
                        sourceKey = "slow.test",
                    )
                val holderStarted = CompletableDeferred<Unit>()
                val releaseHolder = CompletableDeferred<Unit>()
                val holderJob =
                    scope.launch {
                        gateway.withLease<Unit>(egress, gatewayContext("holder")) {
                            holderStarted.complete(Unit)
                            releaseHolder.await()
                        }
                    }
                withTimeout(2_000L) { holderStarted.await() }

                val queued = CompletableDeferred<Unit>()
                val waiter =
                    scope.async {
                        gateway.withLease<Unit>(
                            egress = egress,
                            context = gatewayContext("waiter"),
                            onWait = { queued.complete(Unit) },
                        ) {
                            error("the waiter must not run while the only slot is held")
                        }
                    }
                withTimeout(2_000L) { queued.await() }

                clock.advanceMs(DefaultNetworkGateway.BUSINESS_QUEUE_WAIT_TIMEOUT_MS)
                gateway.reevaluateWaiters()

                val outcome = withTimeout(2_000L) { waiter.await() }
                val refusal = assertIs<NetworkGateway.LeaseOutcome.Refused>(outcome)
                val admission = assertIs<NetworkGateway.Admission.FailFast>(refusal.admission)
                assertEquals(FailureCode.ResourceStuck, admission.code)
                assertEquals("queueWaitTimeout", admission.reason)

                releaseHolder.complete(Unit)
                withTimeout(2_000L) { holderJob.join() }
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun test_r2_cooldown_source_blocks_effective_cap_for_source() {
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 5_000L, initialWallMs = 1_760_000_000_000L)
            val rateLimitRepo = FakeRateLimitRepository()
            val credentials = CredentialGenerationTracker(FakeTokenStore("gho_tok"), FakeHostTokenRepository())
            val gateway =
                DefaultNetworkGateway(
                    cooldownSource = DefaultEgressCooldownSource(rateLimitRepo, credentials, clock),
                    monotonicClock = clock,
                )
            assertTrue(gateway.effectiveCapForSource("api.github.com", "api.github.com") > 0)
            assertTrue(gateway.effectiveCapForSource(UpdateEgress.BACKEND_HOST, UpdateEgress.BACKEND_HOST) > 0)

            rateLimitRepo.updateRateLimit(
                RateLimitInfo(
                    limit = 5_000,
                    remaining = 0,
                    resetTimestamp = (clock.wallNowMs() / 1_000L) + 120L,
                    resource = "core",
                ),
            )
            assertEquals(0, gateway.effectiveCapForSource("api.github.com", "api.github.com"))

            BackendRateLimitTracker.updateSnapshotForTest(
                BackendRateLimitTracker.Snapshot(
                    remaining = 0,
                    retryAfterHeader = "60",
                    isRateLimited = true,
                    recordedAtEpochMs = clock.wallNowMs(),
                ),
            )
            assertEquals(0, gateway.effectiveCapForSource(UpdateEgress.BACKEND_HOST, UpdateEgress.BACKEND_HOST))

            clock.advanceMs(180_000L)
            assertTrue(gateway.effectiveCapForSource("api.github.com", "api.github.com") > 0)
            assertTrue(gateway.effectiveCapForSource(UpdateEgress.BACKEND_HOST, UpdateEgress.BACKEND_HOST) > 0)
        }
    }

    private fun assertBackfillAssertions(metrics: BackfillMetrics) {
        val githubPeak = metrics.peakBySource["api.github.com"]?.get() ?: 0
        assertTrue(githubPeak in 1..3, "Saturated source A must remain capped <= 3, got $githubPeak")
        listOf("js:plugin-a", "js:plugin-b", "js:plugin-c").forEach { sourceKey ->
            val peak = metrics.peakBySource[sourceKey]?.get() ?: 0
            assertTrue(peak in 1..2, "Dynamic source $sourceKey must stay capped <= 2, got $peak")
        }
        assertTrue(
            metrics.globalPeak.get() in 10..16,
            "Real gateway backfill peak expected 10..16, got ${metrics.globalPeak.get()}",
        )
        assertTrue(metrics.jsStartedWhileGithubPending.get() > 0, "JS sources must backfill before source A finishes")
        assertTrue(metrics.admittedCalls.get() >= 190, "Must route through real gateway admission, got ${metrics.admittedCalls.get()}")
        assertEquals(
            0,
            metrics.refusedAdmissions.get(),
            "Suspended hosts are not drained through the gateway FailFast path anymore",
        )
    }

    private fun realGatewayChecker(
        gateway: DefaultNetworkGateway,
        hostByPackage: Map<String, String>,
        metrics: BackfillMetrics,
    ): UpdateWindowChecker =
        UpdateWindowChecker { request ->
            val sourceKey = hostByPackage.getValue(request.packageName)
            val host = if (sourceKey.startsWith("js:")) "$sourceKey.invalid" else sourceKey
            val egress =
                NetworkEgress(
                    host = host,
                    credentialGroup = "cg:$sourceKey",
                    trafficClass = NetworkTrafficClass.BatchScan,
                    source = NetworkSource.UpdateCheck,
                    sourceKey = sourceKey,
                )
            val ctx =
                NetworkAttemptContext(
                    operationId = request.operationId,
                    owner = "SourceCapAndBackfillTest",
                    attemptId = "window",
                    parentOperationId = request.parentOperationId,
                    demand = request.demand,
                    userInitiated = request.userInitiated,
                    demandProvider = request.demandProvider,
                    userInitiatedProvider = request.userInitiatedProvider,
                )
            when (
                val outcome =
                    gateway.withLease(egress, ctx) {
                        executeAdmittedBackfillWork(sourceKey, metrics)
                    }
            ) {
                is NetworkGateway.LeaseOutcome.Executed -> {
                    gateway.reportSignal(egress, AdapterSignal.Ok)
                    if (sourceKey == "api.github.com") metrics.githubCompleted.incrementAndGet()
                    WindowCheckOutcome.Completed(dummyUpToDate())
                }

                is NetworkGateway.LeaseOutcome.Refused -> {
                    metrics.refusedAdmissions.incrementAndGet()
                    WindowCheckOutcome.Failed(outcome.admission.toTaskFailure())
                }
            }
        }

    private suspend fun executeAdmittedBackfillWork(
        sourceKey: String,
        metrics: BackfillMetrics,
    ) {
        metrics.admittedCalls.incrementAndGet()
        val srcActive = metrics.activeBySource.computeIfAbsent(sourceKey) { AtomicInteger(0) }
        val srcPeak = metrics.peakBySource.computeIfAbsent(sourceKey) { AtomicInteger(0) }
        updatePeak(srcPeak, srcActive.incrementAndGet())
        updatePeak(metrics.globalPeak, metrics.globalActive.incrementAndGet())
        try {
            if (sourceKey.startsWith("js:") && metrics.githubCompleted.get() < 40) {
                metrics.jsStartedWhileGithubPending.incrementAndGet()
            }
            delay(if (sourceKey == "api.github.com") 20L else 10L)
        } finally {
            metrics.globalActive.decrementAndGet()
            srcActive.decrementAndGet()
        }
    }

    private fun NetworkGateway.Admission.toTaskFailure(): TaskFailure =
        when (this) {
            is NetworkGateway.Admission.FailFast -> TaskFailure(code, retryAfterMs, reason)
            is NetworkGateway.Admission.SwitchHop -> TaskFailure(code, retryAfterMs, reason)
            is NetworkGateway.Admission.WaitSignal -> TaskFailure(FailureCode.ResourceStuck, detail = reason)
            is NetworkGateway.Admission.DeferUntil -> TaskFailure(FailureCode.CooldownActive, detail = reason)
            is NetworkGateway.Admission.Grant -> TaskFailure(FailureCode.Unexpected, detail = "queuedGrantRefused")
        }

    private fun NetworkGateway.LeaseOutcome<*>.refusedAdmission(): NetworkGateway.Admission {
        val refusal = assertIs<NetworkGateway.LeaseOutcome.Refused>(this)
        return refusal.admission
    }

    private fun gatewayContext(
        operationId: String,
        demand: TaskDemand = TaskDemand.ForegroundNeeded,
    ): NetworkAttemptContext =
        NetworkAttemptContext(
            operationId = operationId,
            owner = "SourceCapAndBackfillTest",
            demand = demand,
        )

    private fun launchGatewayMutationStress(
        scope: CoroutineScope,
        gateway: DefaultNetworkGateway,
        errorSlot: AtomicReference<Throwable?>,
    ) = scope.launch {
        val churnEgress =
            NetworkEgress(
                host = "churn.test",
                credentialGroup = "cg:churn",
                trafficClass = NetworkTrafficClass.BatchScan,
                source = NetworkSource.UpdateCheck,
                sourceKey = "churn.test",
            )
        var step = 0
        try {
            while (isActive) {
                step += 1
                gateway.reportSignal(churnEgress, AdapterSignal.RateLimited(retryAfterSeconds = 5L))
                gateway.reportSignal(churnEgress, AdapterSignal.HardFail("blip", isConnectivityError = false))
                gateway.reportSignal(churnEgress, AdapterSignal.Ok)
                gateway.registerDynamicSource(DynamicSourceProfile(sourceId = "churn-$step", maxConcurrent = 1))
                gateway.unregisterDynamicSource("churn-$step")
                delay(2L)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            errorSlot.compareAndSet(null, t)
        }
    }

    private suspend fun buildBackfillGateway(
        clock: FakeMonotonicClock,
        reporter: RecordingDiagnosticReporter,
    ): DefaultNetworkGateway {
        val credentials = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
        val gateway =
            DefaultNetworkGateway(
                cooldownSource = DefaultEgressCooldownSource(FakeRateLimitRepository(), credentials, clock),
                monotonicClock = clock,
                reporter = reporter,
                initialConfig =
                    NetworkGatewayConfig(
                        globalMaxConcurrent = 16,
                        hostMaxConcurrent = 4,
                        hostOverrides = mapOf("api.github.com" to 4),
                        credentialGroupMaxConcurrent = 16,
                        trafficClassMaxConcurrent = 16,
                        sourceMaxConcurrent = 4,
                        sourceKeyOverrides = mapOf("api.github.com" to 3),
                        requestsPerWindow = 1_000,
                        maxQueueCapacity = 32,
                        spareShedWatermark = 0.75,
                        poolBudgets =
                            mapOf(
                                DataPoolKind.InteractiveUi to PoolBudget(0, 16),
                                DataPoolKind.MediaProbe to PoolBudget(0, 16),
                                DataPoolKind.BulkTransfer to PoolBudget(0, 16),
                                DataPoolKind.BatchScan to PoolBudget(2, 16),
                            ),
                    ),
            )
        listOf("plugin-a", "plugin-b", "plugin-c").forEach { id ->
            assertIs<DynamicSourceRegistrationResult.Registered>(
                gateway.registerDynamicSource(DynamicSourceProfile(sourceId = id, maxConcurrent = 2)),
            )
        }
        warmHealthyHosts(gateway)
        banUnhealthyHosts(gateway)
        return gateway
    }

    private suspend fun warmHealthyHosts(gateway: DefaultNetworkGateway) {
        val hosts =
            listOf(
                "api.github.com",
                "backend.test",
                "codeberg.org",
                "gitea.test",
                "mirror.test",
                "js:plugin-a",
                "js:plugin-b",
                "js:plugin-c",
                "js:plugin-a.invalid",
                "js:plugin-b.invalid",
                "js:plugin-c.invalid",
            )
        hosts.forEach { host ->
            val egress = NetworkEgress(host, "warm:$host", NetworkTrafficClass.BatchScan, NetworkSource.UpdateCheck, host)
            repeat(ChannelGate.CLEAN_SUCCESSES_FOR_NORMAL) {
                gateway.reportSignal(egress, AdapterSignal.Ok)
            }
        }
    }

    private suspend fun banUnhealthyHosts(gateway: DefaultNetworkGateway) {
        listOf("banned-1.test", "banned-2.test").forEach { host ->
            val egress = NetworkEgress(host, "ban:$host", NetworkTrafficClass.BatchScan, NetworkSource.UpdateCheck, host)
            repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                gateway.reportSignal(egress, AdapterSignal.HardFail("down", isConnectivityError = false))
            }
            assertEquals(ChannelGate.HealthState.Suspended, gateway.channelSnapshot(host).state)
        }
    }

    private fun buildBackfillTargets(): List<PackageTarget> =
        buildList {
            repeat(60) { i -> add(PackageTarget("pkg.github.$i", "api.github.com")) }
            repeat(25) { i -> add(PackageTarget("pkg.backend.$i", "backend.test")) }
            repeat(25) { i -> add(PackageTarget("pkg.codeberg.$i", "codeberg.org")) }
            repeat(25) { i -> add(PackageTarget("pkg.gitea.$i", "gitea.test")) }
            repeat(15) { i -> add(PackageTarget("pkg.mirror.$i", "mirror.test")) }
            repeat(14) { i -> add(PackageTarget("pkg.jsa.$i", "js:plugin-a")) }
            repeat(13) { i -> add(PackageTarget("pkg.jsb.$i", "js:plugin-b")) }
            repeat(13) { i -> add(PackageTarget("pkg.jsc.$i", "js:plugin-c")) }
            repeat(5) { i -> add(PackageTarget("pkg.ban1.$i", "banned-1.test")) }
            repeat(5) { i -> add(PackageTarget("pkg.ban2.$i", "banned-2.test")) }
        }

    private suspend fun runConcurrentBurst(
        gateway: DefaultNetworkGateway,
        egress: NetworkEgress,
        totalRequests: Int,
        holdMs: Long,
    ): Int {
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        coroutineScope {
            (1..totalRequests)
                .map { idx ->
                    async {
                        val ctx =
                            NetworkAttemptContext(
                                operationId = "burst-$idx",
                                owner = "SourceCapAndBackfillTest",
                                demand = TaskDemand.ForegroundNeeded,
                            )
                        val lease = acquireWithWait(gateway, egress, ctx)
                        val cur = active.incrementAndGet()
                        updatePeak(peak, cur)
                        try {
                            delay(holdMs)
                        } finally {
                            active.decrementAndGet()
                            gateway.release(lease)
                        }
                    }
                }.awaitAll()
        }
        return peak.get()
    }

    private suspend fun acquireWithWait(
        gateway: DefaultNetworkGateway,
        egress: NetworkEgress,
        ctx: NetworkAttemptContext,
    ): NetworkGateway.Lease {
        while (true) {
            when (val admission = gateway.admit(egress, ctx)) {
                is NetworkGateway.Admission.Grant -> return admission.lease

                // Signals are lossy for a not-yet-subscribed waiter; the bounded wait keeps retrying.
                is NetworkGateway.Admission.WaitSignal -> withTimeoutOrNull(250L) { gateway.availabilitySignals.first() }

                else -> error("Unexpected admission during burst: $admission")
            }
        }
    }

    private fun updatePeak(
        peak: AtomicInteger,
        candidate: Int,
    ) {
        while (true) {
            val prev = peak.get()
            if (candidate <= prev) return
            if (peak.compareAndSet(prev, candidate)) return
        }
    }

    private fun dummyUpToDate(): UpdateCheckResult =
        UpdateCheckResult(
            availability = UpdateAvailability.UpToDate,
            reason = UpdateReason.UP_TO_DATE,
        )

    private class BackfillMetrics {
        val activeBySource = ConcurrentHashMap<String, AtomicInteger>()
        val peakBySource = ConcurrentHashMap<String, AtomicInteger>()
        val globalActive = AtomicInteger(0)
        val globalPeak = AtomicInteger(0)
        val jsStartedWhileGithubPending = AtomicInteger(0)
        val githubCompleted = AtomicInteger(0)
        val admittedCalls = AtomicInteger(0)
        val refusedAdmissions = AtomicInteger(0)
    }
}
