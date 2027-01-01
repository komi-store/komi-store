package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Suppress("LongMethod")
class SceneResidencyAndQueueReplayTest {
    @Test
    fun scene648AvatarsAllAdmitWithoutDroppingAndBackgroundDownloadSurvivesSceneClose() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val clock = FakeMonotonicClock(1_000L)
            val registry = DefaultSceneRegistry(nowMonotonicMs = { clock.nowMs() })
            val reporter = RecordingDiagnosticReporter()
            val gateway = buildGateway(clock, scope, reporter, registry)
            val detailsTicket = SceneTicket(SceneSlot.DetailPane, "main:openclaw")
            registry.enterVisible(detailsTicket)
            try {
                // Hold a long-running BackgroundResident download concurrently with the avatar burst.
                val downloadStarted = CompletableDeferred<Unit>()
                val downloadRelease = CompletableDeferred<Unit>()
                val downloadJob =
                    async(Dispatchers.Default) {
                        gateway.withLease(
                            egress = downloadEgress("github.com"),
                            context =
                                NetworkAttemptContext(
                                    operationId = "dl:openclaw-apk",
                                    owner = "download",
                                    demand = TaskDemand.NormalProgress,
                                    residency = RequestResidency.BackgroundResident,
                                ),
                        ) {
                            downloadStarted.complete(Unit)
                            downloadRelease.await()
                            "apk-ok"
                        }
                    }
                withTimeout(2_000L) { downloadStarted.await() }

                // Enqueue 648 foreground SceneBound avatars concurrently and verify zero drops.
                val completed = AtomicInteger(0)
                val avatarJobs =
                    (1..648).map { idx ->
                        async(Dispatchers.Default) {
                            val outcome =
                                gateway.withLease(
                                    egress = mediaEgress("avatars.githubusercontent.com"),
                                    context =
                                        NetworkAttemptContext(
                                            operationId = "avatar-$idx",
                                            owner = "CoilMedia",
                                            demand = TaskDemand.ForegroundNeeded,
                                            residency = RequestResidency.SceneBound(detailsTicket),
                                        ),
                                ) {
                                    delay(1L)
                                    completed.incrementAndGet()
                                }
                            assertIs<NetworkGateway.LeaseOutcome.Executed<Int>>(outcome)
                        }
                    }
                withTimeout(15_000L) { avatarJobs.awaitAll() }
                assertEquals(648, completed.get())

                // Close the Details scene and verify the BackgroundResident download stays 100% alive.
                registry.close(detailsTicket)
                clock.advanceMs(2_000L)
                gateway.reevaluateWaiters()
                assertTrue(downloadJob.isActive, "BackgroundResident download must never be killed by scene close")
                downloadRelease.complete(Unit)
                val dlOutcome = assertIs<NetworkGateway.LeaseOutcome.Executed<String>>(withTimeout(2_000L) { downloadJob.await() })
                assertEquals("apk-ok", dlOutcome.value)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun orphanedSceneWaiterIsPausedAt0MsAndReapedWithWarnAfter500MsWhileReentryRestoresAdmission() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val clock = FakeMonotonicClock(10_000L)
            val registry = DefaultSceneRegistry(nowMonotonicMs = { clock.nowMs() })
            val reporter = RecordingDiagnosticReporter()
            val config = NetworkGatewayConfig(globalMaxConcurrent = 1, hostMaxConcurrent = 1, staticMediaPoolMaxConcurrent = 1)
            val gateway = buildGateway(clock, scope, reporter, registry, config)
            val ticketA = SceneTicket(SceneSlot.DetailPane, "main:a")
            val ticketB = SceneTicket(SceneSlot.DetailPane, "main:b")
            try {
                // First-frame request arriving before DisposableEffect (never deactivated) must admit cleanly.
                val earlyGrant =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(
                            egress = uiEgress("api.github.com"),
                            context =
                                NetworkAttemptContext(
                                    operationId = "early-a",
                                    owner = "Details",
                                    demand = TaskDemand.ForegroundNeeded,
                                    residency = RequestResidency.SceneBound(ticketA),
                                ),
                        ),
                    ).lease

                registry.enterVisible(ticketA)
                val queued = CompletableDeferred<Unit>()
                val orphanJob =
                    async {
                        gateway.withLease(
                            egress = uiEgress("api.github.com"),
                            context =
                                NetworkAttemptContext(
                                    operationId = "orphan-a",
                                    owner = "Details",
                                    demand = TaskDemand.ForegroundNeeded,
                                    residency = RequestResidency.SceneBound(ticketA),
                                ),
                            onWait = { queued.complete(Unit) },
                        ) { "must-not-run" }
                    }
                withTimeout(2_000L) { queued.await() }

                // Switch to ticketB without cancelling orphanJob; at t+100ms (inside 500ms grace) slot must NOT be granted.
                registry.enterVisible(ticketB)
                gateway.release(earlyGrant)
                clock.advanceMs(100L)
                gateway.reevaluateWaiters()
                assertTrue(orphanJob.isActive, "Orphaned waiter must stay parked inside 500ms grace without getting a new slot")
                assertTrue(
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .none { it.fallbackKind == "OrphanedSceneWaiterReaped" },
                )

                // Past 500ms grace, orphanJob is reaped with WARN OrphanedSceneWaiterReaped.
                clock.advanceMs(500L)
                gateway.reevaluateWaiters()
                val refused = assertIs<NetworkGateway.LeaseOutcome.Refused>(withTimeout(2_000L) { orphanJob.await() })
                val failFast = assertIs<NetworkGateway.Admission.FailFast>(refused.admission)
                assertEquals(FailureCode.ResourceStuck, failFast.code)
                assertEquals("orphanedSceneWaiter", failFast.reason)
                val reapedEvent =
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .single { it.fallbackKind == "OrphanedSceneWaiterReaped" }
                assertEquals(DiagnosticSeverity.WARN, reapedEvent.severity)

                // Re-entering ticketA clears inactiveSince and restores immediate admission.
                registry.enterVisible(ticketA)
                val restoredGrant =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(
                            egress = uiEgress("api.github.com"),
                            context =
                                NetworkAttemptContext(
                                    operationId = "restored-a",
                                    owner = "Details",
                                    demand = TaskDemand.ForegroundNeeded,
                                    residency = RequestResidency.SceneBound(ticketA),
                                ),
                        ),
                    ).lease
                gateway.release(restoredGrant)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun deferUntilCooldownIsExemptFromStallTimeoutAndSteadyProgressPreventsTailEviction() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val clock = FakeMonotonicClock(1_000L)
            val reporter = RecordingDiagnosticReporter()
            val config =
                NetworkGatewayConfig(
                    globalMaxConcurrent = 2,
                    hostMaxConcurrent = 2,
                    requestsPerWindow = 1,
                    requestWindowMs = 45_000L,
                )
            val gateway = buildGateway(clock, scope, reporter, registry = null, config = config)
            try {
                // Consume the 1 request/45s window slot, then queue a second request that gets DeferUntil(+45s).
                val first =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(
                            egress = uiEgress("cool.example"),
                            context = NetworkAttemptContext("win-1", "Tests", residency = RequestResidency.BackgroundResident),
                        ),
                    ).lease
                gateway.release(first)

                val deferredQueued = CompletableDeferred<Unit>()
                val deferredJob =
                    async {
                        gateway.withLease(
                            egress = uiEgress("cool.example"),
                            context = NetworkAttemptContext("win-2", "Tests", residency = RequestResidency.BackgroundResident),
                            onWait = { deferredQueued.complete(Unit) },
                        ) { "after-45s-window" }
                    }
                withTimeout(2_000L) { deferredQueued.await() }

                // Advance 35s (> 30s business limit, < 45s readyAtMs): must NOT falsely stall-timeout during cooldown.
                clock.advanceMs(35_000L)
                gateway.mutex.withLock { gateway.wakeNextWaitersLocked() }
                assertTrue(deferredJob.isActive, "Waiter inside DeferUntil(45s) window must not stall-timeout at 35s")

                // Advance past 45s: request window expires and waiter completes cleanly.
                clock.advanceMs(11_000L)
                gateway.mutex.withLock { gateway.wakeNextWaitersLocked() }
                val outcome = assertIs<NetworkGateway.LeaseOutcome.Executed<String>>(withTimeout(2_000L) { deferredJob.await() })
                assertEquals("after-45s-window", outcome.value)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun steadyMediaProgressPreventsTailEvictionPast15sWhileTrueStallTriggersMediaQueueStallTimeout() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val clock = FakeMonotonicClock(1_000L)
            val reporter = RecordingDiagnosticReporter()
            val config = NetworkGatewayConfig(globalMaxConcurrent = 1, staticMediaPoolMaxConcurrent = 1, mediaHostMaxConcurrent = 1)
            val gateway = buildGateway(clock, scope, reporter, registry = null, config = config)
            try {
                var held =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(
                            egress = mediaEgress("avatars.githubusercontent.com"),
                            context = NetworkAttemptContext("lead-0", "CoilMedia", residency = RequestResidency.BackgroundResident),
                        ),
                    ).lease
                val tailQueued = CompletableDeferred<Unit>()
                val tailJob =
                    async {
                        gateway.withLease(
                            egress = mediaEgress("avatars.githubusercontent.com"),
                            context = NetworkAttemptContext("tail", "CoilMedia", residency = RequestResidency.BackgroundResident),
                            onWait = { tailQueued.complete(Unit) },
                        ) { "tail-ok" }
                    }
                withTimeout(2_000L) { tailQueued.await() }

                // Simulate steady progress every 10s up to 20s (> 15s total queue time) via pool progress refreshes.
                clock.advanceMs(10_000L)
                gateway.mutex.withLock {
                    gateway.recordPoolProgressLocked(isStaticMediaMux = true, nowMs = clock.nowMs())
                    gateway.wakeNextWaitersLocked()
                }
                clock.advanceMs(10_000L)
                gateway.mutex.withLock {
                    gateway.recordPoolProgressLocked(isStaticMediaMux = true, nowMs = clock.nowMs())
                    gateway.wakeNextWaitersLocked()
                }
                assertTrue(tailJob.isActive, "Steady pool progress every 10s must keep queued tail alive past 20s")

                // Now stall with zero progress for 15s: tail must be evicted with MediaQueueStallTimeout.
                clock.advanceMs(GatewayWaitQueue.MEDIA_QUEUE_WAIT_TIMEOUT_MS)
                gateway.mutex.withLock { gateway.wakeNextWaitersLocked() }
                val refused = assertIs<NetworkGateway.LeaseOutcome.Refused>(withTimeout(2_000L) { tailJob.await() })
                val failFast = assertIs<NetworkGateway.Admission.FailFast>(refused.admission)
                assertEquals(FailureCode.ResourceStuck, failFast.code)
                assertTrue(
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .any { it.fallbackKind == "MediaQueueStallTimeout" },
                )
                gateway.release(held)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun cancel1000QueuedForegroundWaitersCompletesCleanlyWithZeroLeaks() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val clock = FakeMonotonicClock(1_000L)
            val registry = DefaultSceneRegistry(nowMonotonicMs = { clock.nowMs() })
            val ticket = SceneTicket(SceneSlot.DetailPane, "main:bulk-cancel")
            registry.enterVisible(ticket)
            val gateway =
                buildGateway(
                    clock = clock,
                    scope = scope,
                    reporter = RecordingDiagnosticReporter(),
                    registry = registry,
                    config = NetworkGatewayConfig(globalMaxConcurrent = 1, staticMediaPoolMaxConcurrent = 1, mediaHostMaxConcurrent = 1),
                )
            try {
                val held =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(
                            egress = mediaEgress("avatars.githubusercontent.com"),
                            context = NetworkAttemptContext("hold", "CoilMedia", residency = RequestResidency.SceneBound(ticket)),
                        ),
                    ).lease
                val queuedCount = AtomicInteger(0)
                val allQueued = CompletableDeferred<Unit>()
                val jobs =
                    (1..1_000).map { idx ->
                        async(Dispatchers.Default) {
                            gateway.withLease(
                                egress = mediaEgress("avatars.githubusercontent.com"),
                                context = NetworkAttemptContext("q-$idx", "CoilMedia", residency = RequestResidency.SceneBound(ticket)),
                                onWait = {
                                    if (queuedCount.incrementAndGet() == 1_000) allQueued.complete(Unit)
                                },
                            ) { Unit }
                        }
                    }
                withTimeout(5_000L) { allQueued.await() }
                assertEquals(1_000, gateway.pendingWaiterCountForTest())
                jobs.forEach { it.cancel() }
                jobs.forEach { it.join() }
                assertEquals(0, gateway.pendingWaiterCountForTest())
                gateway.release(held)
                assertEquals(0, gateway.ledger.activeStaticMediaTotal)
            } finally {
                scope.cancel()
            }
        }

    private fun buildGateway(
        clock: FakeMonotonicClock,
        scope: CoroutineScope,
        reporter: RecordingDiagnosticReporter,
        registry: DefaultSceneRegistry?,
        config: NetworkGatewayConfig = NetworkGatewayConfig(requestsPerWindow = 500),
    ): DefaultNetworkGateway {
        val credentials = CredentialGenerationTracker(FakeTokenStore("gho_tok"), FakeHostTokenRepository())
        return DefaultNetworkGateway(
            cooldownSource = DefaultEgressCooldownSource(FakeRateLimitRepository(), credentials, clock),
            monotonicClock = clock,
            reporter = reporter,
            scope = scope,
            initialConfig = config,
            sceneRegistry = registry,
        )
    }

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

    private fun downloadEgress(host: String): NetworkEgress =
        NetworkEgress(
            host = host,
            credentialGroup = "download:$host",
            trafficClass = NetworkTrafficClass.BulkTransfer,
            source = NetworkSource.Details,
            sourceKey = "download:$host",
        )
}
