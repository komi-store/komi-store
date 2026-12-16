package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.network.BackendRateLimitTracker
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.scheduling.DynamicSourceProfile
import zed.rainxch.core.domain.scheduling.DynamicSourceRegistrationResult
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.NetworkAdmissionOutcome
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.lang.reflect.Modifier
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress(
    "LargeClass",
    "LongMethod",
    "MagicNumber",
    "CyclomaticComplexMethod",
    "TooGenericExceptionCaught",
    "ReturnCount",
)
class GatewayKernelHardeningTest {
    @AfterTest
    fun tearDown() {
        BackendRateLimitTracker.resetForTest()
    }

    @Test
    fun media_probe_ok_and_soft_glitch_do_not_change_shared_host_snapshot() =
        runBlocking {
            val gateway = gateway()
            val sharedHost = "shared-readme.example"
            val sharedEgress = egress(host = sharedHost, group = "app:$sharedHost")
            val mediaEgress =
                egress(
                    host = sharedHost,
                    group = "media:$sharedHost",
                    trafficClass = NetworkTrafficClass.MediaProbe,
                    sourceKey = "media:$sharedHost",
                )

            // Put the shared host into a real Cautious entry (not a cold lookup).
            gateway.reportSignal(sharedEgress, AdapterSignal.SoftGlitch("readme-404"))
            assertEquals(ChannelGate.HealthState.Cautious, gateway.channelSnapshot(sharedHost).state)

            repeat(ChannelGate.CLEAN_SUCCESSES_FOR_NORMAL) {
                gateway.reportSignal(mediaEgress, AdapterSignal.Ok)
            }
            val cautious = gateway.channelSnapshot(sharedHost)
            assertEquals(ChannelGate.HealthState.Cautious, cautious.state)
            assertEquals(0, cautious.cleanSuccesses)

            // Warm the shared host to Normal, then verify media SoftGlitch/TargetTerminal are inert.
            repeat(ChannelGate.CLEAN_SUCCESSES_FOR_NORMAL) {
                gateway.reportSignal(sharedEgress, AdapterSignal.Ok)
            }
            assertEquals(ChannelGate.HealthState.Normal, gateway.channelSnapshot(sharedHost).state)

            gateway.reportSignal(mediaEgress, AdapterSignal.SoftGlitch("media-500"))
            gateway.reportSignal(mediaEgress, AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.TargetNotFound))

            val normal = gateway.channelSnapshot(sharedHost)
            assertEquals(ChannelGate.HealthState.Normal, normal.state)
            assertEquals(ChannelGate.CLEAN_SUCCESSES_FOR_NORMAL, normal.cleanSuccesses)
            assertEquals(0, normal.hardFailures)
        }

    @Test
    fun media_probe_hard_fail_zombie_and_connectivity_error_do_not_touch_shared_host() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway = gateway(clock = clock)
            val sharedHost = "shared-avatar.example"
            val sharedEgress = egress(host = sharedHost, group = "app:$sharedHost")
            val mediaEgress =
                egress(
                    host = sharedHost,
                    group = "media:$sharedHost",
                    trafficClass = NetworkTrafficClass.MediaProbe,
                    sourceKey = "media:$sharedHost",
                )
            repeat(ChannelGate.CLEAN_SUCCESSES_FOR_NORMAL) {
                gateway.reportSignal(sharedEgress, AdapterSignal.Ok)
            }
            assertEquals(ChannelGate.HealthState.Normal, gateway.channelSnapshot(sharedHost).state)

            gateway.reportSignal(mediaEgress, AdapterSignal.ZombieChanged(delta = 1, crashed = true))
            repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                gateway.reportSignal(mediaEgress, AdapterSignal.HardFail("media-timeout", isConnectivityError = true))
            }

            val snapshot = gateway.channelSnapshot(sharedHost)
            assertEquals(ChannelGate.HealthState.Normal, snapshot.state)
            assertEquals(0, snapshot.hardFailures)
            assertEquals(0, snapshot.activeZombies)
            assertFalse(gateway.isOfflineSuspended())
            assertTrue(gateway.effectiveCapForSource("app:$sharedHost", sharedHost) > 0)
        }

    @Test
    fun media_probe_rate_limit_keeps_only_its_adapter_cooldown_and_does_not_block_shared_host() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway =
                gateway(
                    clock = clock,
                    connectivityJudge = ConnectivityJudge { ConnectivityJudge.Verdict.Offline },
                )

            // Shared host Normal.
            val host = "shared-media.example"
            val sharedEgress = egress(host = host, group = "app:$host", sourceKey = "app:$host")
            repeat(ChannelGate.CLEAN_SUCCESSES_FOR_NORMAL) {
                gateway.reportSignal(sharedEgress, AdapterSignal.Ok)
            }
            assertEquals(ChannelGate.HealthState.Normal, gateway.channelSnapshot(host).state)

            val mediaEgress =
                egress(
                    host = host,
                    group = "media:$host",
                    trafficClass = NetworkTrafficClass.MediaProbe,
                    sourceKey = "media:$host",
                )
            gateway.reportSignal(mediaEgress, AdapterSignal.RateLimited(retryAfterSeconds = 120L))

            // Shared host snapshot, cap lookup, and non-media admission are untouched.
            assertEquals(ChannelGate.HealthState.Normal, gateway.channelSnapshot(host).state)
            assertFalse(gateway.cooldownAndFreeze.isHostCooldownBlocked(host, clock.nowMs()))
            assertTrue(gateway.effectiveCapForSource("app:$host", host) > 0)
            val sharedGrant =
                assertIs<NetworkGateway.Admission.Grant>(
                    gateway.admit(sharedEgress, context("shared-after-media-429", TaskDemand.ForegroundNeeded)),
                )
            gateway.release(sharedGrant.lease)

            // The media credential group itself is still paused.
            val mediaOutcome =
                assertIs<NetworkGateway.Admission.FailFast>(
                    gateway.admit(mediaEgress, context("media-after-429", TaskDemand.ForegroundNeeded)),
                )
            assertEquals(FailureCode.CooldownActive, mediaOutcome.code)

            // Media 429 must not mark the host as rate limited for connectivity exoneration.
            repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                gateway.reportSignal(
                    sharedEgress,
                    AdapterSignal.HardFail("connectivity", isConnectivityError = true),
                )
            }
            assertEquals(ChannelGate.HealthState.Cautious, gateway.channelSnapshot(host).state)
            assertTrue(gateway.isOfflineSuspended())
            assertEquals(0, gateway.effectiveCapForSource("app:$host", host))
            gateway.onNetworkGenerationChanged()
            assertFalse(gateway.isOfflineSuspended())

            // Mirror-probe credential groups are excluded from the host snapshot as well.
            val mirrorHost = "mirror-probe.example"
            val mirrorEgress =
                egress(
                    host = mirrorHost,
                    group = "mirror-probe:$mirrorHost",
                    trafficClass = NetworkTrafficClass.MediaProbe,
                    sourceKey = "mirror:$mirrorHost",
                )
            gateway.reportSignal(mirrorEgress, AdapterSignal.RateLimited(retryAfterSeconds = 120L))
            assertFalse(gateway.cooldownAndFreeze.isHostCooldownBlocked(mirrorHost, clock.nowMs()))
            assertTrue(gateway.effectiveCapForSource("app:$mirrorHost", mirrorHost) > 0)
        }

    @Test
    fun media_probe_signals_never_claim_the_shared_piggyback_probe() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val probeCalls = AtomicInteger(0)
                val probeStarted = CompletableDeferred<Unit>()
                val probeGate = CompletableDeferred<Unit>()
                val gateway =
                    gateway(
                        clock = clock,
                        scope = scope,
                        channelProber =
                            ChannelGate.Prober {
                                probeCalls.incrementAndGet()
                                probeStarted.complete(Unit)
                                probeGate.await()
                                false
                            },
                    )
                val bannedHost = "banned-target.example"
                val bannedEgress = egress(host = bannedHost, group = "g:banned")
                repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                    gateway.reportSignal(bannedEgress, AdapterSignal.HardFail("503", isConnectivityError = false))
                }
                assertEquals(ChannelGate.HealthState.Suspended, gateway.channelSnapshot(bannedHost).state)
                clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_0_MS + 1_000L)

                val mediaEgress =
                    egress(
                        host = "media-only.example",
                        group = "media:media-only.example",
                        trafficClass = NetworkTrafficClass.MediaProbe,
                        sourceKey = "media:media-only.example",
                    )
                val mediaSignals =
                    listOf(
                        AdapterSignal.Ok,
                        AdapterSignal.SoftGlitch("media-500"),
                        AdapterSignal.RateLimited(retryAfterSeconds = 60L),
                        AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                        AdapterSignal.HardFail("media-io", isConnectivityError = false),
                        AdapterSignal.ZombieChanged(delta = 1, crashed = false),
                    )
                for (signal in mediaSignals) {
                    gateway.reportSignal(mediaEgress, signal)
                }
                delay(200L)
                assertEquals(0, probeCalls.get(), "media signals must never claim the shared piggyback probe")

                // A non-media signal still claims it, proving the setup is valid.
                gateway.reportSignal(egress(host = "healthy-trigger.example"), AdapterSignal.Ok)
                withTimeout(5_000L) { probeStarted.await() }
                assertEquals(1, probeCalls.get())
                probeGate.complete(Unit)
                Unit
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun media_probe_ok_does_not_clear_anonymous_direct_restriction() =
        runBlocking {
            val gateway = gateway()
            val anonEgress =
                NetworkEgress(
                    host = DefaultNetworkGateway.GITHUB_API_HOST,
                    credentialGroup = "github-core:anon",
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    source = NetworkSource.Browse,
                    sourceKey = "github-core:anon",
                )
            val refused =
                assertIs<NetworkGateway.Admission.FailFast>(
                    gateway.admit(anonEgress, context("anon-direct", TaskDemand.ForegroundNeeded)),
                )
            assertEquals(FailureCode.AuthRequired, refused.code)
            assertTrue(gateway.statusFlow.value.isAnonymousDirectRestricted)

            gateway.reportSignal(
                egress(
                    host = DefaultNetworkGateway.GITHUB_API_HOST,
                    group = "media:api.github.com",
                    trafficClass = NetworkTrafficClass.MediaProbe,
                    sourceKey = "media:api.github.com",
                ),
                AdapterSignal.Ok,
            )
            assertTrue(gateway.statusFlow.value.isAnonymousDirectRestricted)
        }

    @Test
    fun cancelling_a_request_while_connectivity_judgement_is_suspended_releases_probe_gate() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val judgeStarted = CompletableDeferred<Unit>()
                val judgeGate = CompletableDeferred<Unit>()
                val judgeCalls = AtomicInteger(0)
                val gateway =
                    gateway(
                        clock = clock,
                        scope = scope,
                        connectivityJudge =
                            ConnectivityJudge {
                                if (judgeCalls.incrementAndGet() == 1) {
                                    judgeStarted.complete(Unit)
                                    judgeGate.await()
                                }
                                ConnectivityJudge.Verdict.Online
                            },
                    )
                val failing = egress(host = "cancel-judge.example", group = "g:cancel-judge")
                val signal = AdapterSignal.HardFail("io", isConnectivityError = true)
                val triggering =
                    scope.async {
                        repeat(DefaultNetworkGateway.CONNECTIVITY_TRIGGER_COUNT) {
                            gateway.reportSignal(failing, signal)
                        }
                    }
                withTimeout(5_000L) { judgeStarted.await() }
                triggering.cancel()
                try {
                    triggering.await()
                } catch (_: CancellationException) {
                    // expected
                }

                repeat(DefaultNetworkGateway.CONNECTIVITY_TRIGGER_COUNT) {
                    gateway.reportSignal(failing, signal)
                }
                assertEquals(2, judgeCalls.get())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun stale_online_verdict_does_not_clear_new_generation_offline_suspension() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val judgeStarted = CompletableDeferred<Unit>()
                val judgeGate = CompletableDeferred<ConnectivityJudge.Verdict>()
                val judgeCalls = AtomicInteger(0)
                val gateway =
                    gateway(
                        clock = clock,
                        scope = scope,
                        connectivityJudge =
                            ConnectivityJudge {
                                if (judgeCalls.incrementAndGet() == 1) {
                                    judgeStarted.complete(Unit)
                                    judgeGate.await()
                                } else {
                                    ConnectivityJudge.Verdict.Offline
                                }
                            },
                    )
                val failing = egress(host = "stale-online.example", group = "g:stale-online")
                val signal = AdapterSignal.HardFail("io", isConnectivityError = true)
                val oldProbe =
                    scope.async {
                        repeat(DefaultNetworkGateway.CONNECTIVITY_TRIGGER_COUNT) {
                            gateway.reportSignal(failing, signal)
                        }
                    }
                withTimeout(5_000L) { judgeStarted.await() }

                gateway.onNetworkGenerationChanged()
                repeat(DefaultNetworkGateway.CONNECTIVITY_TRIGGER_COUNT) {
                    gateway.reportSignal(failing, signal)
                }
                assertTrue(gateway.isOfflineSuspended())

                judgeGate.complete(ConnectivityJudge.Verdict.Online)
                withTimeout(5_000L) { oldProbe.await() }
                assertTrue(gateway.isOfflineSuspended())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun stale_offline_verdict_does_not_suspend_a_new_generation() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val judgeStarted = CompletableDeferred<Unit>()
                val judgeGate = CompletableDeferred<ConnectivityJudge.Verdict>()
                val judgeCalls = AtomicInteger(0)
                val gateway =
                    gateway(
                        clock = clock,
                        scope = scope,
                        connectivityJudge =
                            ConnectivityJudge {
                                if (judgeCalls.incrementAndGet() == 1) {
                                    judgeStarted.complete(Unit)
                                    judgeGate.await()
                                } else {
                                    ConnectivityJudge.Verdict.Online
                                }
                            },
                    )
                val failing = egress(host = "stale-offline.example", group = "g:stale-offline")
                val signal = AdapterSignal.HardFail("io", isConnectivityError = true)
                val oldProbe =
                    scope.async {
                        repeat(DefaultNetworkGateway.CONNECTIVITY_TRIGGER_COUNT) {
                            gateway.reportSignal(failing, signal)
                        }
                    }
                withTimeout(5_000L) { judgeStarted.await() }

                gateway.onNetworkGenerationChanged()
                repeat(DefaultNetworkGateway.CONNECTIVITY_TRIGGER_COUNT) {
                    gateway.reportSignal(failing, signal)
                }
                assertFalse(gateway.isOfflineSuspended())

                judgeGate.complete(ConnectivityJudge.Verdict.Offline)
                withTimeout(5_000L) { oldProbe.await() }
                assertFalse(gateway.isOfflineSuspended())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun network_generation_change_and_soft_reset_release_connectivity_probe_cooldown() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val judgeCalls = AtomicInteger(0)
            val gateway =
                gateway(
                    clock = clock,
                    connectivityJudge =
                        ConnectivityJudge {
                            judgeCalls.incrementAndGet()
                            ConnectivityJudge.Verdict.Online
                        },
                )
            val failing = egress(host = "cooldown-probe.example", group = "g:cooldown-probe")
            val signal = AdapterSignal.HardFail("io", isConnectivityError = true)

            repeat(DefaultNetworkGateway.CONNECTIVITY_TRIGGER_COUNT) { gateway.reportSignal(failing, signal) }
            assertEquals(1, judgeCalls.get())
            repeat(DefaultNetworkGateway.CONNECTIVITY_TRIGGER_COUNT) { gateway.reportSignal(failing, signal) }
            assertEquals(1, judgeCalls.get())

            gateway.onNetworkGenerationChanged()
            repeat(DefaultNetworkGateway.CONNECTIVITY_TRIGGER_COUNT) { gateway.reportSignal(failing, signal) }
            assertEquals(2, judgeCalls.get())
            repeat(DefaultNetworkGateway.CONNECTIVITY_TRIGGER_COUNT) { gateway.reportSignal(failing, signal) }
            assertEquals(2, judgeCalls.get())

            gateway.resetSoftState()
            repeat(DefaultNetworkGateway.CONNECTIVITY_TRIGGER_COUNT) { gateway.reportSignal(failing, signal) }
            assertEquals(3, judgeCalls.get())
        }

    @Test
    fun stale_piggyback_probe_result_does_not_trip_ban_after_generation_change() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val probeStarted = CompletableDeferred<Unit>()
                val probeGate = CompletableDeferred<Boolean>()
                val gateway =
                    gateway(
                        clock = clock,
                        scope = scope,
                        channelProber =
                            ChannelGate.Prober {
                                probeStarted.complete(Unit)
                                probeGate.await()
                            },
                    )
                val bannedHost = "ban-target.example"
                val bannedEgress = egress(host = bannedHost, group = "g:ban-target")
                repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                    gateway.reportSignal(bannedEgress, AdapterSignal.HardFail("500", isConnectivityError = false))
                }
                assertEquals(ChannelGate.HealthState.Suspended, gateway.channelSnapshot(bannedHost).state)
                clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_0_MS + 1_000L)

                gateway.reportSignal(egress(host = "trigger.example"), AdapterSignal.Ok)
                withTimeout(5_000L) { probeStarted.await() }

                gateway.onNetworkGenerationChanged()
                assertEquals(ChannelGate.HealthState.Cautious, gateway.channelSnapshot(bannedHost).state)

                probeGate.complete(false)
                delay(200L)

                val after = gateway.channelSnapshot(bannedHost)
                assertEquals(ChannelGate.HealthState.Cautious, after.state)
                assertEquals(0, after.probeFailures)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun queued_non_foreground_waiter_is_woken_when_pool_floor_capacity_frees() =
        runBlocking {
            for (trafficClass in listOf(NetworkTrafficClass.BulkTransfer, NetworkTrafficClass.MediaProbe)) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                    val gateway =
                        gateway(
                            config =
                                NetworkGatewayConfig(
                                    globalMaxConcurrent = 2,
                                    hostMaxConcurrent = 2,
                                    credentialGroupMaxConcurrent = 2,
                                    trafficClassMaxConcurrent = 2,
                                    sourceMaxConcurrent = 2,
                                    requestsPerWindow = 500,
                                ),
                            clock = clock,
                            scope = scope,
                        )
                    val uiOne =
                        assertIs<NetworkGateway.Admission.Grant>(
                            gateway.admit(
                                egress(host = "ui-1.example", group = "g:ui-1"),
                                context("ui-1", TaskDemand.ForegroundNeeded),
                            ),
                        )
                    val uiTwo =
                        assertIs<NetworkGateway.Admission.Grant>(
                            gateway.admit(
                                egress(host = "ui-2.example", group = "g:ui-2"),
                                context("ui-2", TaskDemand.ForegroundNeeded),
                            ),
                        )
                    val waiterEgress =
                        egress(
                            host = "queued-${trafficClass.name}.example",
                            group = "g:queued-${trafficClass.name}",
                            trafficClass = trafficClass,
                            sourceKey = "source-${trafficClass.name}",
                        )
                    val queued = CompletableDeferred<Unit>()
                    val ran = CompletableDeferred<Unit>()
                    val waiter =
                        scope.launch {
                            gateway.withLease(
                                egress = waiterEgress,
                                context = context("queued-${trafficClass.name}", TaskDemand.NormalProgress),
                                onWait = { queued.complete(Unit) },
                            ) {
                                ran.complete(Unit)
                            }
                        }
                    withTimeout(5_000L) { queued.await() }
                    assertFalse(ran.isCompleted)

                    // Global count drops to 1 while the InteractiveUi floor (1) protects the remaining
                    // shared slot; the queued non-foreground waiter must still be classified grantable.
                    gateway.release(uiOne.lease)
                    withTimeout(5_000L) { ran.await() }
                    waiter.join()
                    gateway.release(uiTwo.lease)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun queue_wake_preview_does_not_consume_rate_limit_clamped_diagnostic() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock =
                    FakeMonotonicClock(initialMonotonicMs = 1_000L, initialWallMs = 1_760_000_000_000L)
                val rateLimit = FakeRateLimitRepository()
                val reporter = RecordingDiagnosticReporter()
                val gateway =
                    gateway(
                        config =
                            NetworkGatewayConfig(
                                globalMaxConcurrent = 1,
                                hostMaxConcurrent = 2,
                                credentialGroupMaxConcurrent = 2,
                                trafficClassMaxConcurrent = 2,
                                sourceMaxConcurrent = 2,
                                requestsPerWindow = 500,
                            ),
                        clock = clock,
                        reporter = reporter,
                        scope = scope,
                        rateLimit = rateLimit,
                    )
                val holder =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(
                            egress(host = "holder.example", group = "g:holder"),
                            context("holder", TaskDemand.ForegroundNeeded),
                        ),
                    )
                val backendEgress =
                    NetworkEgress(
                        host = UpdateEgress.BACKEND_HOST,
                        credentialGroup = UpdateEgress.BACKEND_GROUP,
                        trafficClass = NetworkTrafficClass.Metadata,
                        source = NetworkSource.UpdateCheck,
                    )
                val queued = CompletableDeferred<Unit>()
                val waiter =
                    scope.async {
                        gateway.withLease(
                            egress = backendEgress,
                            context =
                                NetworkAttemptContext(
                                    operationId = "backend-waiter",
                                    owner = "tests",
                                    demand = TaskDemand.NormalProgress,
                                ),
                            onWait = { queued.complete(Unit) },
                        ) {}
                    }
                withTimeout(5_000L) { queued.await() }

                // A 5s Retry-After clamps up to the 60s floor and must still warn on the real admission.
                rateLimit.updateRateLimit(
                    RateLimitInfo(60, 0, 0L, "backend", retryAfterSeconds = 5L),
                )
                gateway.reevaluateWaiters()

                val outcome = withTimeout(5_000L) { waiter.await() }
                assertIs<NetworkGateway.LeaseOutcome.Refused>(outcome)
                val clamped =
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .filter { it.fallbackKind == "RateLimitClamped" && it.stage == "network-admission" }
                assertEquals(1, clamped.size)
                assertEquals("belowMinFloor", clamped.single().detailCode)
                gateway.release(holder.lease)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun unregistering_dynamic_source_wakes_blocked_waiter_and_normalizes_id() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val gateway =
                    gateway(
                        config =
                            NetworkGatewayConfig(
                                globalMaxConcurrent = 4,
                                hostMaxConcurrent = 4,
                                credentialGroupMaxConcurrent = 4,
                                trafficClassMaxConcurrent = 4,
                                sourceMaxConcurrent = 4,
                                requestsPerWindow = 500,
                            ),
                        clock = clock,
                        scope = scope,
                    )
                // Warm the waiter host to Normal so only the dynamic source cap blocks it initially.
                val waiterHostEgress = egress(host = "dyn-waiter.example", group = "g:dyn-waiter")
                repeat(ChannelGate.CLEAN_SUCCESSES_FOR_NORMAL) {
                    gateway.reportSignal(waiterHostEgress, AdapterSignal.Ok)
                }
                assertEquals(ChannelGate.HealthState.Normal, gateway.channelSnapshot("dyn-waiter.example").state)

                val profile = DynamicSourceProfile(sourceId = "Warm-Source", maxConcurrent = 1)
                val registered = assertIs<DynamicSourceRegistrationResult.Registered>(gateway.registerDynamicSource(profile))
                assertEquals("js:warm-source", registered.sourceKey)
                assertNotNull(gateway.dynamicSourceProfile(" JS:WARM-SOURCE "))
                assertEquals("js:warm-source", gateway.dynamicSourceProfile("js:warm-source")?.sourceKey)

                val sourceKey = registered.sourceKey
                val holderEgress =
                    NetworkEgress(
                        host = "dyn-holder.example",
                        credentialGroup = "g:dyn-holder",
                        trafficClass = NetworkTrafficClass.InteractiveUi,
                        source = NetworkSource.Browse,
                        sourceKey = sourceKey,
                    )
                val holder =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(holderEgress, context("dyn-holder", TaskDemand.ForegroundNeeded)),
                    )
                val waiterEgress =
                    NetworkEgress(
                        host = "dyn-waiter.example",
                        credentialGroup = "g:dyn-waiter",
                        trafficClass = NetworkTrafficClass.InteractiveUi,
                        source = NetworkSource.Browse,
                        sourceKey = sourceKey,
                    )
                val queued = CompletableDeferred<Unit>()
                val ran = CompletableDeferred<Unit>()
                val waiter =
                    scope.launch {
                        gateway.withLease(
                            egress = waiterEgress,
                            context = context("dyn-waiter", TaskDemand.ForegroundNeeded),
                            onWait = { queued.complete(Unit) },
                        ) {
                            ran.complete(Unit)
                        }
                    }
                withTimeout(5_000L) { queued.await() }
                assertFalse(ran.isCompleted, "dynamic source cap 1 must block the second request")

                assertTrue(gateway.unregisterDynamicSource(" JS:WARM-SOURCE "))
                withTimeout(5_000L) { ran.await() }
                waiter.join()
                assertNull(gateway.dynamicSourceProfile(sourceKey))
                gateway.release(holder.lease)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun concurrent_freeze_and_generation_reads_stay_consistent() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            // These readers are intentionally tight, non-suspending loops. Keep them off the
            // shared Default dispatcher so a 2-core CI runner cannot starve the test's own
            // withContext(Dispatchers.Default) call while the readers are spinning.
            val readersDispatcher = Executors.newFixedThreadPool(4).asCoroutineDispatcher()
            val stop = AtomicBoolean(false)
            try {
                withTimeout(15_000L) {
                    val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                    val gateway = gateway(clock = clock, scope = scope)
                    val metadata =
                        egress(host = DefaultNetworkGateway.GITHUB_API_HOST, group = "github-core:auth#1")
                    val readers =
                        (1..4).map {
                            scope.async(readersDispatcher) {
                                var reads = 0L
                                while (!stop.get()) {
                                    gateway.networkGeneration
                                    gateway.hasActiveAuthFreeze()
                                    gateway.isAuthFreezeBlocking(metadata)
                                    gateway.statusFlow.value
                                    gateway.effectiveCapForSource(metadata.sourceKey, metadata.host)
                                    reads += 1
                                }
                                reads
                            }
                        }

                    val freeze = gateway.acquireAuthFreeze(AuthFreezeLease.Scope.GitHubApi, timeoutMs = 60_000L)
                    assertTrue(freeze.isActive)
                    assertTrue(withContext(Dispatchers.Default) { freeze.isActive })
                    assertTrue(gateway.hasActiveAuthFreeze())
                    assertTrue(gateway.isAuthFreezeBlocking(metadata))
                    gateway.notifyNetworkChanged("initial")
                    freeze.release()
                    assertFalse(freeze.isActive)
                    assertFalse(withContext(Dispatchers.Default) { freeze.isActive })
                    assertFalse(gateway.hasActiveAuthFreeze())

                    val iterations = 100
                    repeat(iterations) { index ->
                        val lease = gateway.acquireAuthFreeze(AuthFreezeLease.Scope.GitHubApi, timeoutMs = 60_000L)
                        gateway.notifyNetworkChanged("stress-$index")
                        lease.release()
                    }
                    stop.set(true)
                    val reads = readers.awaitAll()
                    assertTrue(reads.sum() > 0L)
                    assertEquals(iterations + 1L, gateway.networkGeneration)
                    assertFalse(gateway.hasActiveAuthFreeze())
                }
            } finally {
                stop.set(true)
                scope.cancel()
                readersDispatcher.close()
            }
        }

    @Test
    fun lock_free_read_fields_are_published_as_volatile_on_jvm() {
        assertTrue(Modifier.isVolatile(DefaultNetworkGateway::class.java.getDeclaredField("networkGen").modifiers))
        assertTrue(
            Modifier.isVolatile(
                GatewayCooldownAndFreezeTracker::class.java.getDeclaredField("activeFreezesSnapshot").modifiers,
            ),
        )
        assertTrue(
            Modifier.isVolatile(
                GatewayCooldownAndFreezeTracker.FreezeRecord::class.java.getDeclaredField("active").modifiers,
            ),
        )
        assertTrue(
            Modifier.isVolatile(
                UpdateOperationModels.WindowOperation::class.java.getDeclaredField("stopRequested").modifiers,
            ),
        )
        assertTrue(
            Modifier.isVolatile(
                UpdateOperationModels.CheckAllOperation::class.java.getDeclaredField("stopRequested").modifiers,
            ),
        )
    }

    @Test
    fun notify_network_changed_reports_generation_reason_and_only_safe_proxy_types() =
        runBlocking {
            val reporter = RecordingDiagnosticReporter()
            val gateway = gateway(reporter = reporter)

            gateway.notifyNetworkChanged("proxyBootstrap")

            val event =
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .last { it.fallbackKind == "NetworkGenerationAdvanced" }
            assertEquals(DiagnosticSeverity.INFO, event.severity)
            assertEquals("network-gateway", event.stage)
            assertEquals("proxyBootstrap", event.detailCode)
            assertEquals(gateway.networkGeneration.toString(), event.extraData["networkGeneration"])
            assertNotNull(event.extraData["proxyTypes"])
            assertTrue(!event.extraData.values.any { it.contains("://") || it.contains("@") })
        }

    @Test
    fun fifty_normal_media_grants_emit_no_admission_events_but_media_refusals_still_do() =
        runBlocking {
            val reporter = RecordingDiagnosticReporter()
            val gateway =
                gateway(
                    config =
                        NetworkGatewayConfig(
                            globalMaxConcurrent = 1,
                            hostMaxConcurrent = 1,
                            credentialGroupMaxConcurrent = 1,
                            trafficClassMaxConcurrent = 1,
                            sourceMaxConcurrent = 1,
                        ),
                    reporter = reporter,
                )
            val media =
                egress(
                    host = "media-noise.example",
                    group = "media:media-noise.example",
                    trafficClass = NetworkTrafficClass.MediaProbe,
                    sourceKey = "media:media-noise.example",
                )
            repeat(50) { index ->
                val grant = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(media, context("media-$index")))
                gateway.release(grant.lease)
            }
            assertTrue(
                reporter.events.filterIsInstance<NetworkAdmissionOutcome>().isEmpty(),
                "normal media grants must not flood admission diagnostics",
            )

            val held = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(media, context("media-held")))
            val refused = gateway.admit(media, context("media-refused"))
            assertTrue(refused !is NetworkGateway.Admission.Grant)
            assertTrue(
                reporter.events
                    .filterIsInstance<NetworkAdmissionOutcome>()
                    .any { it.trafficClass == "MediaProbe" },
                "media refusals must still be reported",
            )
            gateway.release(held.lease)
        }

    @Test
    fun channel_ban_trip_and_probe_settlement_emit_structured_events() =
        runBlocking {
            val reporter = RecordingDiagnosticReporter()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val probeStarted = CompletableDeferred<Unit>()
            val probeGate = CompletableDeferred<Boolean>()
            val gateway =
                gateway(
                    clock = clock,
                    reporter = reporter,
                    scope = scope,
                    channelProber =
                        ChannelGate.Prober {
                            probeStarted.complete(Unit)
                            probeGate.await()
                        },
                )
            try {
                val bannedHost = "ban-event.example"
                val bannedEgress = egress(host = bannedHost, group = "g:ban-event")
                repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                    gateway.reportSignal(bannedEgress, AdapterSignal.HardFail("500", isConnectivityError = false))
                }
                val banEvents =
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .filter { it.fallbackKind == "ChannelBanTripped" }
                assertEquals(1, banEvents.size)
                assertEquals(DiagnosticSeverity.WARN, banEvents.single().severity)
                assertEquals("channel-gate", banEvents.single().stage)
                assertEquals(bannedHost, banEvents.single().host)

                clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_0_MS + 1_000L)
                gateway.reportSignal(egress(host = "trigger-event.example"), AdapterSignal.Ok)
                withTimeout(5_000L) { probeStarted.await() }
                probeGate.complete(false)
                withTimeout(5_000L) {
                    while (
                        reporter.events
                            .filterIsInstance<SchedulingFallbackEvent>()
                            .none { it.fallbackKind == "ChannelProbeSettled" }
                    ) {
                        delay(5L)
                    }
                }
                val probeEvent =
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .first { it.fallbackKind == "ChannelProbeSettled" }
                assertEquals(DiagnosticSeverity.WARN, probeEvent.severity)
                assertEquals("channel-probe", probeEvent.stage)
                assertNotNull(probeEvent.host)
                assertEquals(1, banEvents.size, "an already-banned host must not emit a duplicate ban trip")
            } finally {
                scope.cancel()
            }
        }

    private fun gateway(
        config: NetworkGatewayConfig = NetworkGatewayConfig(),
        clock: FakeMonotonicClock = FakeMonotonicClock(initialMonotonicMs = 1_000L),
        reporter: RecordingDiagnosticReporter = RecordingDiagnosticReporter(),
        scope: CoroutineScope? = null,
        channelProber: ChannelGate.Prober = ChannelGate.Prober { false },
        connectivityJudge: ConnectivityJudge = ConnectivityJudge { ConnectivityJudge.Verdict.Online },
        rateLimit: FakeRateLimitRepository = FakeRateLimitRepository(),
    ): DefaultNetworkGateway {
        val tracker = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
        return DefaultNetworkGateway(
            cooldownSource = DefaultEgressCooldownSource(rateLimit, tracker, clock),
            monotonicClock = clock,
            reporter = reporter,
            scope = scope,
            channelProber = channelProber,
            connectivityJudge = connectivityJudge,
            initialConfig = config,
        )
    }

    private fun egress(
        host: String,
        group: String = "g:$host",
        trafficClass: NetworkTrafficClass = NetworkTrafficClass.Metadata,
        source: NetworkSource = NetworkSource.Browse,
        sourceKey: String = host,
    ): NetworkEgress =
        NetworkEgress(
            host = host,
            credentialGroup = group,
            trafficClass = trafficClass,
            source = source,
            sourceKey = sourceKey,
        )

    private fun context(
        id: String,
        demand: TaskDemand = TaskDemand.NormalProgress,
    ): NetworkAttemptContext =
        NetworkAttemptContext(
            operationId = id,
            owner = "tests",
            demand = demand,
        )
}
