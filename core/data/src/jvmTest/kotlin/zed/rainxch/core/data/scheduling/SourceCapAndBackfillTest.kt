package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
                        maxWaitSignalRetries = 200,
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
                assertBackfillAssertions(metrics, updateTasks)
            } finally {
                workScope.cancel()
            }
        }
    }

    @Test
    fun test_b_bounded_queue_sheds_spare_at_high_watermark_and_rejects_at_hard_cap_with_diagnostics() {
        val reporter = RecordingDiagnosticReporter()
        val gate =
            WindowExecutionGate<String>(
                capacityProvider = { 1 },
                maxQueueCapacityProvider = { 8 },
                spareShedWatermarkProvider = { 0.75 },
                reporter = reporter,
            )

        repeat(6) { idx ->
            assertEquals(WindowExecutionGate.EnqueueResult.Enqueued, gate.enqueue("fg-$idx", { TaskDemand.ForegroundNeeded }))
        }
        assertEquals(
            WindowExecutionGate.EnqueueResult.ShedSpareAtWatermark,
            gate.enqueue("spare-1", { TaskDemand.SpareCapacityOnly }),
        )
        assertEquals(WindowExecutionGate.EnqueueResult.Enqueued, gate.enqueue("fg-6", { TaskDemand.ForegroundNeeded }))
        assertEquals(WindowExecutionGate.EnqueueResult.Enqueued, gate.enqueue("fg-7", { TaskDemand.ForegroundNeeded }))
        assertEquals(
            WindowExecutionGate.EnqueueResult.RejectedQueueFull,
            gate.enqueue("fg-overflow", { TaskDemand.ForegroundNeeded }),
        )
        assertEquals(8, gate.peakQueuedCount)
        assertEquals(8, gate.pendingSize)

        val fallbacks = reporter.events.filterIsInstance<SchedulingFallbackEvent>()
        assertTrue(fallbacks.any { it.fallbackKind == "QueueWatermarkShed" && it.severity == DiagnosticSeverity.WARN })
        assertTrue(fallbacks.any { it.fallbackKind == "QueueCapacitySaturated" && it.severity == DiagnosticSeverity.ERROR })
    }

    @Test
    fun test_cautious_single_slot_prioritizes_interactive_ui_over_batch_scan() {
        val gate = WindowExecutionGate<String>(capacity = 1)
        gate.enqueue("batch-1", { TaskDemand.NormalProgress }, { "api.github.com" })
        gate.enqueue("spare-1", { TaskDemand.SpareCapacityOnly }, { "api.github.com" })
        gate.enqueue("batch-2", { TaskDemand.NormalProgress }, { "api.github.com" })
        gate.enqueue("ui-foreground", { TaskDemand.ForegroundNeeded }, { "api.github.com" })

        val chosen =
            gate.pollNextReady(
                nowMonotonicMs = 1_000L,
                currentSignalEpoch = 0L,
                activeCountForSource = { 0 },
                effectiveCapForSource = { ChannelGate.CAUTIOUS_MAX_CONCURRENT },
            )
        assertEquals("ui-foreground", chosen)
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

    private fun assertBackfillAssertions(
        metrics: BackfillMetrics,
        updateTasks: UpdateTasksImpl,
    ) {
        val githubPeak = metrics.peakBySource["api.github.com"]?.get() ?: 0
        assertTrue(githubPeak in 1..3, "Saturated source A must remain capped <= 3, got $githubPeak")
        assertTrue(
            metrics.globalPeak.get() in 10..16,
            "Real gateway backfill peak expected 10..16, got ${metrics.globalPeak.get()}",
        )
        assertTrue(metrics.jsStartedWhileGithubPending.get() > 0, "JS sources must backfill before source A finishes")
        assertTrue(metrics.admittedCalls.get() >= 190, "Must route through real gateway.admit, got ${metrics.admittedCalls.get()}")
        assertTrue(
            updateTasks.peakQueuedCountForTest <= 16,
            "Real UpdateTasksImpl queue peak must stay bounded <= 16, got ${updateTasks.peakQueuedCountForTest}",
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
            request.onHostSelected(host)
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
                    demand = request.demand,
                    userInitiated = request.userInitiated,
                )
            when (val admission = gateway.admit(egress, ctx)) {
                is NetworkGateway.Admission.Grant -> {
                    executeAdmittedBackfillWork(gateway, egress, admission.lease, sourceKey, metrics)
                }

                is NetworkGateway.Admission.WaitSignal -> {
                    WindowCheckOutcome.WaitSignal(admission.bucketId, admission.reason)
                }

                is NetworkGateway.Admission.DeferUntil -> {
                    WindowCheckOutcome.DeferUntil(admission.monotonicAtMs, admission.reason)
                }

                is NetworkGateway.Admission.FailFast -> {
                    WindowCheckOutcome.Failed(TaskFailure(admission.code, admission.retryAfterMs, admission.reason))
                }

                is NetworkGateway.Admission.SwitchHop -> {
                    WindowCheckOutcome.Failed(TaskFailure(admission.code, admission.retryAfterMs, admission.reason))
                }
            }
        }

    private suspend fun executeAdmittedBackfillWork(
        gateway: DefaultNetworkGateway,
        egress: NetworkEgress,
        lease: NetworkGateway.Lease,
        sourceKey: String,
        metrics: BackfillMetrics,
    ): WindowCheckOutcome {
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
            gateway.release(lease)
        }
        gateway.reportSignal(egress, AdapterSignal.Ok)
        if (sourceKey == "api.github.com") metrics.githubCompleted.incrementAndGet()
        return WindowCheckOutcome.Completed(dummyUpToDate())
    }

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
                is NetworkGateway.Admission.WaitSignal -> withTimeout(2_000L) { gateway.availabilitySignals.first() }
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
    }
}
