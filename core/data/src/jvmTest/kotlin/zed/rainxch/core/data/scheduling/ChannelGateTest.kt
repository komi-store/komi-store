package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.network.BackendRateLimitTracker
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LargeClass")
class ChannelGateTest {
    @Test
    fun new_instance_cold_starts_in_cautious_and_soft_glitch_never_trips_ban_pool() =
        runBlocking {
            val clock = FakeMonotonicClock()
            val gateway = newGateway(clock = clock)
            val hostEgress = egress("backend.example")

            // Cold start is Cautious(target = 1): second concurrent request on same host waits.
            assertEquals(ChannelGate.HealthState.Cautious, gateway.channelSnapshot("backend.example").state)
            val first = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(hostEgress, CONTEXT))
            val second = assertIs<NetworkGateway.Admission.WaitSignal>(gateway.admit(hostEgress, CONTEXT))
            assertEquals("host:backend.example", second.bucketId)
            gateway.release(first.lease)

            // 10 consecutive SoftGlitch signals NEVER increment hardFailures and NEVER trip.
            repeat(10) {
                gateway.reportSignal(hostEgress, AdapterSignal.SoftGlitch("hopMissFallbackable"))
            }
            val snap = gateway.channelSnapshot("backend.example")
            assertEquals(ChannelGate.HealthState.Cautious, snap.state)
            assertEquals(0, snap.hardFailures)

            // TargetTerminal applies zero penalty even after promoting to Normal.
            gateway.reportSignal(hostEgress, AdapterSignal.Ok)
            gateway.reportSignal(hostEgress, AdapterSignal.Ok)
            assertEquals(ChannelGate.HealthState.Normal, gateway.channelSnapshot("backend.example").state)

            gateway.reportSignal(hostEgress, AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.TargetNotFound))
            assertEquals(ChannelGate.HealthState.Normal, gateway.channelSnapshot("backend.example").state)
        }

    @Test
    fun hard_fail_trips_at_three_uses_15s_60s_180s_cooldowns_and_20m_expiry() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gate = ChannelGate()

            gate.onHardFail("h1", clock.nowMs(), isConnectivityError = false)
            gate.onHardFail("h1", clock.nowMs(), isConnectivityError = false)
            assertEquals(ChannelGate.HealthState.Cautious, gate.snapshot("h1", clock.nowMs()).state)

            // 3rd HardFail trips into Suspended with 15s cooldown (probeFailures = 0).
            gate.onHardFail("h1", clock.nowMs(), isConnectivityError = false)
            val s0 = gate.snapshot("h1", clock.nowMs())
            assertEquals(ChannelGate.HealthState.Suspended, s0.state)
            assertEquals(0, s0.probeFailures)
            assertEquals(1_000L + ChannelGate.BAN_COOLDOWN_TIER_0_MS, s0.suspendedUntilMs)

            // Failed probe 1 -> probeFailures = 1 -> 60s cooldown.
            clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_0_MS)
            gate.onProbeResult("h1", succeeded = false, nowMs = clock.nowMs())
            val s1 = gate.snapshot("h1", clock.nowMs())
            assertEquals(1, s1.probeFailures)
            assertEquals(clock.nowMs() + ChannelGate.BAN_COOLDOWN_TIER_1_MS, s1.suspendedUntilMs)

            // Failed probe 2 -> probeFailures = 2 -> 180s cooldown.
            clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_1_MS)
            gate.onProbeResult("h1", succeeded = false, nowMs = clock.nowMs())
            val s2 = gate.snapshot("h1", clock.nowMs())
            assertEquals(2, s2.probeFailures)
            assertEquals(clock.nowMs() + ChannelGate.BAN_COOLDOWN_TIER_2_MS, s2.suspendedUntilMs)

            // 20-minute max expiry automatically returns host to Cautious.
            clock.advanceMs(ChannelGate.MAX_BAN_EXPIRY_MS)
            assertEquals(ChannelGate.HealthState.Cautious, gate.snapshot("h1", clock.nowMs()).state)
        }

    @Test
    fun repeated_probe_failures_and_retrips_do_not_refresh_first_ban_time_and_20m_expiry_still_applies() {
        val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
        val gate = ChannelGate()

        repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
            gate.onHardFail("h1", clock.nowMs(), isConnectivityError = false)
        }
        val firstTripAtMs = clock.nowMs()
        assertEquals(ChannelGate.HealthState.Suspended, gate.snapshot("h1", firstTripAtMs).state)

        // Probe failures and later hard-fail re-trips extend cooldowns but never the 20m total window.
        clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_0_MS)
        gate.onProbeResult("h1", succeeded = false, nowMs = clock.nowMs())
        clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_1_MS)
        gate.onProbeResult("h1", succeeded = false, nowMs = clock.nowMs())
        clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_2_MS)
        repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
            gate.onHardFail("h1", clock.nowMs(), isConnectivityError = false)
        }
        val retripped = gate.snapshot("h1", clock.nowMs())
        assertEquals(ChannelGate.HealthState.Suspended, retripped.state)
        assertEquals(clock.nowMs() + ChannelGate.BAN_COOLDOWN_TIER_2_MS, retripped.suspendedUntilMs)

        val expiryAtMs = firstTripAtMs + ChannelGate.MAX_BAN_EXPIRY_MS
        assertEquals(ChannelGate.HealthState.Suspended, gate.snapshot("h1", expiryAtMs - 1L).state)
        assertEquals(ChannelGate.HealthState.Cautious, gate.snapshot("h1", expiryAtMs).state)

        // Expiry cleared the first trip time, so a fresh trip starts a new 20m window.
        clock.advanceMs(expiryAtMs - clock.nowMs())
        repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
            gate.onHardFail("h1", clock.nowMs(), isConnectivityError = false)
        }
        val freshTripAtMs = clock.nowMs()
        assertEquals(ChannelGate.HealthState.Suspended, gate.snapshot("h1", freshTripAtMs).state)
        assertEquals(
            ChannelGate.HealthState.Suspended,
            gate.snapshot("h1", freshTripAtMs + ChannelGate.MAX_BAN_EXPIRY_MS - 1L).state,
        )
        assertEquals(
            ChannelGate.HealthState.Cautious,
            gate.snapshot("h1", freshTripAtMs + ChannelGate.MAX_BAN_EXPIRY_MS).state,
        )
    }

    @Test
    fun ban_pool_selection_orders_by_probe_failures_then_last_tried_at_and_piggybacks_single_flight_probe() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val probeGate = CompletableDeferred<Boolean>()
                val probedHosts = mutableListOf<String>()
                val probeCount = AtomicInteger(0)
                val gateway =
                    newGateway(
                        clock = clock,
                        scope = scope,
                        prober =
                            ChannelGate.Prober { host ->
                                probeCount.incrementAndGet()
                                synchronized(probedHosts) { probedHosts += host }
                                probeGate.await()
                            },
                    )

                // Trip host-b first (lastTriedAt = 1_000), then host-a (lastTriedAt = 2_000).
                repeat(3) { gateway.reportSignal(egress("host-b"), AdapterSignal.HardFail("500")) }
                clock.advanceMs(1_000L)
                repeat(3) { gateway.reportSignal(egress("host-a"), AdapterSignal.HardFail("500")) }

                // Still inside 15s ban cooldown: 0 probes even when host-healthy succeeds.
                gateway.reportSignal(egress("host-healthy"), AdapterSignal.Ok)
                delay(50)
                assertEquals(0, probeCount.get())

                // Advance past 15s cooldown: host-b has earlier lastTriedAtMs -> selected first!
                clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_0_MS)
                gateway.reportSignal(egress("host-healthy"), AdapterSignal.Ok)
                // Second Ok while probe is in flight must NOT launch a second concurrent probe (single-flight).
                gateway.reportSignal(egress("host-healthy"), AdapterSignal.Ok)

                withTimeout(2_000L) {
                    while (probeCount.get() == 0) delay(10)
                }
                delay(50)
                assertEquals(1, probeCount.get())
                assertEquals(listOf("host-b"), synchronized(probedHosts) { probedHosts.toList() })

                // Probe succeeds -> host-b enters Cautious with pendingProbeConfirmation = true;
                // probeFailures stays preserved until 2 real business Ok signals!
                probeGate.complete(true)
                withTimeout(2_000L) {
                    while (gateway.channelSnapshot("host-b").state != ChannelGate.HealthState.Cautious) delay(10)
                }
                assertTrue(gateway.channelSnapshot("host-b").pendingProbeConfirmation)

                // Immediate real HardFail during confirmation bounces right back to Suspended with probeFailures = 1!
                gateway.reportSignal(egress("host-b"), AdapterSignal.HardFail("502"))
                val bounced = gateway.channelSnapshot("host-b")
                assertEquals(ChannelGate.HealthState.Suspended, bounced.state)
                assertEquals(1, bounced.probeFailures)
                assertEquals(clock.nowMs() + ChannelGate.BAN_COOLDOWN_TIER_1_MS, bounced.suspendedUntilMs)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun single_channel_never_fires_duplicate_probe_for_itself_and_two_real_wins_clear_probe_failures() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val probeCount = AtomicInteger(0)
                val gateway =
                    newGateway(
                        clock = clock,
                        scope = scope,
                        prober =
                            ChannelGate.Prober {
                                probeCount.incrementAndGet()
                                true
                            },
                    )

                repeat(3) { gateway.reportSignal(egress("only-host"), AdapterSignal.HardFail("500")) }
                clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_0_MS)
                // Single-host traffic on the same host does not self-probe.
                gateway.reportSignal(egress("only-host"), AdapterSignal.HardFail("500"))
                delay(50)
                assertEquals(0, probeCount.get())

                // Explicit Retry ice-break penetrates soft ban once, then 2 real business wins promote to Normal & clear probeFailures.
                val iceBreak =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(egress("only-host"), CONTEXT.copy(userInitiated = true, userTappedRetry = true)),
                    )
                gateway.release(iceBreak.lease)
                gateway.reportSignal(egress("only-host"), AdapterSignal.Ok)
                assertEquals(ChannelGate.HealthState.Cautious, gateway.channelSnapshot("only-host").state)
                gateway.reportSignal(egress("only-host"), AdapterSignal.Ok)
                val promoted = gateway.channelSnapshot("only-host")
                assertEquals(ChannelGate.HealthState.Normal, promoted.state)
                assertEquals(0, promoted.probeFailures)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun connectivity_judge_offline_exonerates_channels_and_suspends_master_gate_while_online_preserves_counts() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            var verdict = ConnectivityJudge.Verdict.Offline
            val judgeCalls = AtomicInteger(0)
            val gateway =
                newGateway(
                    clock = clock,
                    connectivityJudge =
                        ConnectivityJudge {
                            judgeCalls.incrementAndGet()
                            verdict
                        },
                )

            // 3 connectivity HardFails in 10s window trigger ConnectivityJudge -> Offline.
            repeat(3) {
                gateway.reportSignal(egress("host-x"), AdapterSignal.HardFail("connectTimeout", isConnectivityError = true))
            }
            assertEquals(1, judgeCalls.get())
            assertTrue(gateway.isOfflineSuspended())
            // Innocent channel was exonerated back to clean Cautious.
            val exonerated = gateway.channelSnapshot("host-x")
            assertEquals(ChannelGate.HealthState.Cautious, exonerated.state)
            assertEquals(0, exonerated.hardFailures)

            // Non-user traffic fails fast with NetworkUnreachable while offline gate is suspended.
            val offlineRefused = assertIs<NetworkGateway.Admission.FailFast>(gateway.admit(egress("host-x"), CONTEXT))
            assertEquals(FailureCode.NetworkUnreachable, offlineRefused.code)

            // Network change reopens the master gate.
            gateway.onNetworkGenerationChanged()
            assertFalse(gateway.isOfflineSuspended())

            // Now simulate Online verdict after 30s probe cooldown: channel counts are NOT exonerated.
            verdict = ConnectivityJudge.Verdict.Online
            clock.advanceMs(DefaultNetworkGateway.CONNECTIVITY_PROBE_COOLDOWN_MS)
            repeat(3) {
                gateway.reportSignal(egress("host-y"), AdapterSignal.HardFail("connectTimeout", isConnectivityError = true))
            }
            assertEquals(2, judgeCalls.get())
            assertFalse(gateway.isOfflineSuspended())
            assertEquals(ChannelGate.HealthState.Suspended, gateway.channelSnapshot("host-y").state)

            // Within 30s cooldown, ConnectivityJudge is NOT called again.
            repeat(3) {
                gateway.reportSignal(egress("host-z"), AdapterSignal.HardFail("connectTimeout", isConnectivityError = true))
            }
            assertEquals(2, judgeCalls.get())
        }

    @Test
    fun auth_control_429_only_records_auth_group_cooldown_and_keeps_shared_host_healthy() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway = newGateway(clock = clock)
            val host = "api.github.com"
            val sharedEgress = egress(host = host, group = "github-core:auth#1")
            gateway.reportSignal(sharedEgress, AdapterSignal.Ok)
            gateway.reportSignal(sharedEgress, AdapterSignal.Ok)
            assertEquals(ChannelGate.HealthState.Normal, gateway.channelSnapshot(host).state)
            val healthySnapshot = gateway.channelSnapshot(host)
            val sharedCapBefore = gateway.effectiveCapForSource(host, host)
            assertTrue(sharedCapBefore > 0)

            val authEgress =
                NetworkEgress(
                    host = host,
                    credentialGroup = "auth:$host",
                    trafficClass = NetworkTrafficClass.AuthControl,
                    source = NetworkSource.Auth,
                    sourceKey = host,
                )
            gateway.reportSignal(authEgress, AdapterSignal.RateLimited(retryAfterSeconds = 60L))

            val snapshotAfter = gateway.channelSnapshot(host)
            assertEquals(ChannelGate.HealthState.Normal, snapshotAfter.state)
            assertEquals(healthySnapshot.hardFailures, snapshotAfter.hardFailures)
            assertEquals(healthySnapshot.cleanSuccesses, snapshotAfter.cleanSuccesses)
            assertEquals(sharedCapBefore, gateway.effectiveCapForSource(host, host))
            assertNull(gateway.cooldownAndFreeze.effectiveCooldown(sharedEgress, clock.nowMs()))
            val authCooldown = assertNotNull(gateway.cooldownAndFreeze.effectiveCooldown(authEgress, clock.nowMs()))
            assertTrue(authCooldown.remainingMs > 0L)
            assertTrue(authCooldown.isAccountScoped)
        }

    @Test
    fun auth_control_429_does_not_mark_the_host_rate_limited_for_connectivity_exoneration() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway =
                newGateway(
                    clock = clock,
                    connectivityJudge = ConnectivityJudge { ConnectivityJudge.Verdict.Offline },
                )
            val host = "api.github.com"
            val authEgress =
                NetworkEgress(
                    host = host,
                    credentialGroup = "auth:$host",
                    trafficClass = NetworkTrafficClass.AuthControl,
                    source = NetworkSource.Auth,
                    sourceKey = host,
                )
            gateway.reportSignal(authEgress, AdapterSignal.RateLimited(retryAfterSeconds = 60L))

            val failingEgress = egress(host = host, group = "g:$host")
            repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                gateway.reportSignal(
                    failingEgress,
                    AdapterSignal.HardFail("connectivity", isConnectivityError = true),
                )
            }

            assertEquals(ChannelGate.HealthState.Cautious, gateway.channelSnapshot(host).state)
            assertTrue(gateway.isOfflineSuspended())
            gateway.onNetworkGenerationChanged()
            assertFalse(gateway.isOfflineSuspended())
        }

    @Test
    fun auth_protocol_rejections_do_not_penalize_shared_host_or_clear_anonymous_restriction() =
        runBlocking {
            val gateway = newGateway()
            val host = "api.github.com"
            val anonEgress = egress(host = host, group = "github:anon", source = NetworkSource.Browse)
            val anonRefusal = assertIs<NetworkGateway.Admission.FailFast>(gateway.admit(anonEgress, CONTEXT))
            assertEquals(FailureCode.AuthRequired, anonRefusal.code)
            assertTrue(gateway.statusFlow.value.isAnonymousDirectRestricted)

            val authEgress =
                NetworkEgress(
                    host = host,
                    credentialGroup = "auth:$host",
                    trafficClass = NetworkTrafficClass.AuthControl,
                    source = NetworkSource.Auth,
                    sourceKey = host,
                )
            repeat(3) {
                gateway.reportSignal(
                    authEgress,
                    AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized),
                )
            }

            val snapshot = gateway.channelSnapshot(host)
            assertEquals(ChannelGate.HealthState.Cautious, snapshot.state)
            assertEquals(0, snapshot.hardFailures)
            assertEquals(0, snapshot.cleanSuccesses)
            assertTrue(gateway.statusFlow.value.isAnonymousDirectRestricted)
        }

    @Test
    fun reset_soft_state_clears_bans_and_reports_warn_while_network_change_keeps_account_429() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val reporter = RecordingDiagnosticReporter()
            val gateway = newGateway(clock = clock, reporter = reporter)

            val connHost = egress("conn.example")
            repeat(3) { gateway.reportSignal(connHost, AdapterSignal.HardFail("io", isConnectivityError = true)) }
            assertEquals(ChannelGate.HealthState.Suspended, gateway.channelSnapshot("conn.example").state)

            // Account-scoped 429 on GitHub must survive network change.
            val authedGithub = egress(host = "api.github.com", group = "github-core:auth#1")
            gateway.reportSignal(authedGithub, AdapterSignal.RateLimited(retryAfterSeconds = 120L))

            gateway.onNetworkGenerationChanged()
            assertEquals(ChannelGate.HealthState.Cautious, gateway.channelSnapshot("conn.example").state)
            val still429 = assertIs<NetworkGateway.Admission.FailFast>(gateway.admit(authedGithub, CONTEXT))
            assertEquals(FailureCode.CooldownActive, still429.code)

            // Non-connectivity ban cleared by resetSoftState() + WARN SoftStateReset.
            repeat(3) { gateway.reportSignal(connHost, AdapterSignal.HardFail("http500", isConnectivityError = false)) }
            assertEquals(ChannelGate.HealthState.Suspended, gateway.channelSnapshot("conn.example").state)
            gateway.resetSoftState()
            assertEquals(ChannelGate.HealthState.Cautious, gateway.channelSnapshot("conn.example").state)
            assertTrue(
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .any { it.fallbackKind == "SoftStateReset" && it.severity == DiagnosticSeverity.WARN },
            )
        }

    @Test
    fun prefetch_is_blocked_while_channel_is_cautious_and_allowed_once_normal() =
        runBlocking {
            val gateway = newGateway()
            val hostEgress = egress("cdn.example", source = NetworkSource.Prefetch)

            val refused =
                assertIs<NetworkGateway.Admission.FailFast>(
                    gateway.admit(hostEgress, CONTEXT.copy(demand = TaskDemand.SpareCapacityOnly)),
                )
            assertEquals(FailureCode.NetworkUnreachable, refused.code)

            gateway.reportSignal(egress("cdn.example"), AdapterSignal.Ok)
            gateway.reportSignal(egress("cdn.example"), AdapterSignal.Ok)
            val granted =
                assertIs<NetworkGateway.Admission.Grant>(
                    gateway.admit(hostEgress, CONTEXT.copy(demand = TaskDemand.SpareCapacityOnly)),
                )
            gateway.release(granted.lease)
        }

    @Test
    fun cautious_allows_a_spare_capacity_batch_request_and_heals_after_two_ok() =
        runBlocking {
            val gateway = newGateway()
            val batchEgress = egress("batch.example")
            val batchContext = CONTEXT.copy(demand = TaskDemand.SpareCapacityOnly)

            assertEquals(ChannelGate.HealthState.Cautious, gateway.channelSnapshot("batch.example").state)
            val first = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(batchEgress, batchContext))
            gateway.release(first.lease)
            gateway.reportSignal(batchEgress, AdapterSignal.Ok)
            gateway.reportSignal(batchEgress, AdapterSignal.Ok)

            assertEquals(ChannelGate.HealthState.Normal, gateway.channelSnapshot("batch.example").state)
            val second = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(batchEgress, batchContext))
            gateway.release(second.lease)
        }

    @Test
    fun suspended_still_blocks_both_prefetch_source_and_spare_capacity_batch_requests() =
        runBlocking {
            val gateway = newGateway()
            val host = "suspended.example"
            repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                gateway.reportSignal(egress(host), AdapterSignal.HardFail("http503", isConnectivityError = false))
            }
            assertEquals(ChannelGate.HealthState.Suspended, gateway.channelSnapshot(host).state)

            val prefetch =
                gateway.admit(
                    egress(host, source = NetworkSource.Prefetch),
                    CONTEXT.copy(demand = TaskDemand.NormalProgress),
                )
            assertEquals("prefetchBlockedInDegradedChannel", assertIs<NetworkGateway.Admission.FailFast>(prefetch).reason)

            val spare =
                gateway.admit(
                    egress(host),
                    CONTEXT.copy(demand = TaskDemand.SpareCapacityOnly),
                )
            assertEquals("prefetchBlockedInDegradedChannel", assertIs<NetworkGateway.Admission.FailFast>(spare).reason)
        }

    @Test
    fun effective_cap_for_source_is_zero_while_connectivity_is_offline_suspended() =
        runBlocking {
            val gateway = newGateway()
            assertTrue(gateway.effectiveCapForSource("api.github.com", "api.github.com") > 0)

            gateway.connectivity.offlineSuspended = true

            assertEquals(0, gateway.effectiveCapForSource("api.github.com", "api.github.com"))
            assertEquals(0, gateway.effectiveCapForSource("codeberg.org", "codeberg.org"))
        }

    @Test
    fun offline_ice_break_confirmation_triggers_an_immediate_judge_and_clears_on_ok() =
        runBlocking {
            val gateway = newGateway(connectivityJudge = ConnectivityJudge { ConnectivityJudge.Verdict.Offline })
            val egress = egress("dead-proxy.example")
            repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                gateway.reportSignal(egress, AdapterSignal.HardFail("dead", isConnectivityError = true))
            }
            assertTrue(gateway.isOfflineSuspended())

            val firstIceBreak = CONTEXT.copy(operationId = "offline-ice-1", userInitiated = true, userTappedRetry = true)
            val firstGrant = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress, firstIceBreak))
            assertFalse(gateway.isOfflineSuspended())
            assertTrue(gateway.connectivity.pendingOfflineIceBreakConfirmation)
            gateway.release(firstGrant.lease)

            gateway.reportSignal(egress, AdapterSignal.HardFail("dead", isConnectivityError = true))
            assertTrue(
                gateway.isOfflineSuspended(),
                "a single HardFail while the offline ice break is pending must immediately re-lock offline",
            )
            assertFalse(gateway.connectivity.pendingOfflineIceBreakConfirmation)

            val secondIceBreak = CONTEXT.copy(operationId = "offline-ice-2", userInitiated = true, userTappedRetry = true)
            val secondGrant = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress, secondIceBreak))
            assertTrue(gateway.connectivity.pendingOfflineIceBreakConfirmation)
            gateway.release(secondGrant.lease)
            gateway.reportSignal(egress, AdapterSignal.Ok)
            assertFalse(gateway.connectivity.pendingOfflineIceBreakConfirmation)
        }

    @Test
    fun network_generation_change_clears_server_error_bans_hard_failures_and_non_account_cooldowns_only() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway = newGateway(clock = clock)

            val serverHost = egress("server.example")
            repeat(3) { gateway.reportSignal(serverHost, AdapterSignal.HardFail("http503", isConnectivityError = false)) }
            assertEquals(ChannelGate.HealthState.Suspended, gateway.channelSnapshot("server.example").state)

            val partialHost = egress("partial.example")
            repeat(2) { gateway.reportSignal(partialHost, AdapterSignal.HardFail("http502", isConnectivityError = false)) }
            assertEquals(2, gateway.channelSnapshot("partial.example").hardFailures)

            val nonAccountEgress = egress(host = "api.backend", group = "backend")
            gateway.reportSignal(nonAccountEgress, AdapterSignal.RateLimited(retryAfterSeconds = 120L))

            val accountEgress = egress(host = "api.github.com", group = "github-core:auth#1")
            gateway.reportSignal(accountEgress, AdapterSignal.RateLimited(retryAfterSeconds = 120L))

            gateway.onNetworkGenerationChanged()

            val serverAfter = gateway.channelSnapshot("server.example")
            assertEquals(ChannelGate.HealthState.Cautious, serverAfter.state)
            assertEquals(0, serverAfter.hardFailures)

            val partialAfter = gateway.channelSnapshot("partial.example")
            assertEquals(ChannelGate.HealthState.Cautious, partialAfter.state)
            assertEquals(0, partialAfter.hardFailures)

            val backendGranted = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(nonAccountEgress, CONTEXT))
            gateway.release(backendGranted.lease)

            val accountStillBlocked = assertIs<NetworkGateway.Admission.FailFast>(gateway.admit(accountEgress, CONTEXT))
            assertEquals(FailureCode.CooldownActive, accountStillBlocked.code)
        }

    @Test
    fun preview_does_not_consume_ice_break_until_commit() {
        val gate = ChannelGate()
        repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
            gate.onHardFail("h1", 1_000L, isConnectivityError = false)
        }
        val request =
            ChannelGate.AdmitRequest(
                host = "h1",
                baseCap = 2,
                nowMs = 1_000L,
                userInitiated = true,
                demand = TaskDemand.ForegroundNeeded,
                source = NetworkSource.UpdateCheck,
            )

        val preview = assertIs<ChannelGate.AdmitCheck.Allow>(gate.evaluate(request))
        assertTrue(preview.brokeIce)
        assertEquals(ChannelGate.HealthState.Suspended, gate.snapshot("h1", 1_000L).state)

        gate.applyIceBreak("h1", 1_000L)
        assertEquals(ChannelGate.HealthState.Cautious, gate.snapshot("h1", 1_000L).state)
    }

    @Test
    fun earliest_attention_uses_the_min_of_probe_cooldown_and_twenty_minute_expiry() {
        val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
        val gate = ChannelGate()
        repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
            gate.onHardFail("h1", clock.nowMs(), isConnectivityError = false)
        }
        assertEquals(16_000L, gate.earliestAttentionAtMs(clock.nowMs()))
        clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_0_MS)
        gate.onProbeResult("h1", succeeded = false, nowMs = clock.nowMs())
        assertEquals(76_000L, gate.earliestAttentionAtMs(clock.nowMs()))
        clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_1_MS)
        gate.onProbeResult("h1", succeeded = false, nowMs = clock.nowMs())
        assertEquals(256_000L, gate.earliestAttentionAtMs(clock.nowMs()))
        gate.onProbeResult("h1", succeeded = false, nowMs = 1_100_000L)
        assertEquals(1_201_000L, gate.earliestAttentionAtMs(1_100_000L))
    }

    @Test
    fun suspended_channel_self_probes_at_fifteen_sixty_and_one_eighty_second_tiers() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val waits = Channel<Pair<Long, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
                val probeCount = AtomicInteger(0)
                val gateway =
                    newGateway(
                        clock = clock,
                        scope = scope,
                        prober =
                            ChannelGate.Prober {
                                probeCount.incrementAndGet()
                                false
                            },
                        delayFn = { waitMs ->
                            val release = CompletableDeferred<Unit>()
                            waits.send(waitMs to release)
                            release.await()
                        },
                    )
                repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                    gateway.reportSignal(egress("slow-host"), AdapterSignal.HardFail("500"))
                }
                assertEquals(ChannelGate.HealthState.Suspended, gateway.channelSnapshot("slow-host").state)

                val tier0 = withTimeout(2_000L) { waits.receive() }
                assertEquals(ChannelGate.BAN_COOLDOWN_TIER_0_MS, tier0.first)
                clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_0_MS)
                tier0.second.complete(Unit)
                withTimeout(2_000L) {
                    while (probeCount.get() < 1) delay(10L)
                }

                val tier1 = withTimeout(2_000L) { waits.receive() }
                assertEquals(ChannelGate.BAN_COOLDOWN_TIER_1_MS, tier1.first)
                clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_1_MS)
                tier1.second.complete(Unit)
                withTimeout(2_000L) {
                    while (probeCount.get() < 2) delay(10L)
                }

                val tier2 = withTimeout(2_000L) { waits.receive() }
                assertEquals(ChannelGate.BAN_COOLDOWN_TIER_2_MS, tier2.first)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun offline_suspension_self_wakes_with_subscriber_at_five_then_fifteen_seconds() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val waits = Channel<Pair<Long, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
                var verdict = ConnectivityJudge.Verdict.Offline
                val gateway =
                    newGateway(
                        clock = clock,
                        scope = scope,
                        connectivityJudge = ConnectivityJudge { verdict },
                        delayFn = { waitMs ->
                            val release = CompletableDeferred<Unit>()
                            waits.send(waitMs to release)
                            release.await()
                        },
                    )
                scope.launch { gateway.availabilitySignals.collect {} }
                withTimeout(2_000L) {
                    while (gateway.availabilitySignalsMutable.subscriptionCount.value == 0) delay(10L)
                }
                gateway.connectivity.offlineSuspended = true
                gateway.refreshStatusLocked(clock.nowMs())

                val first = withTimeout(2_000L) { waits.receive() }
                assertEquals(DefaultNetworkGateway.OFFLINE_REJUDGE_FIRST_INTERVAL_MS, first.first)
                clock.advanceMs(first.first)
                first.second.complete(Unit)

                val second = withTimeout(2_000L) { waits.receive() }
                assertEquals(DefaultNetworkGateway.OFFLINE_REJUDGE_RETRY_INTERVAL_MS, second.first)
                verdict = ConnectivityJudge.Verdict.Online
                clock.advanceMs(second.first)
                second.second.complete(Unit)
                withTimeout(2_000L) {
                    while (gateway.isOfflineSuspended()) delay(10L)
                }
                assertFalse(gateway.isOfflineSuspended())
            } finally {
                scope.cancel()
            }
        }

    private fun newGateway(
        clock: FakeMonotonicClock = FakeMonotonicClock(),
        reporter: RecordingDiagnosticReporter = RecordingDiagnosticReporter(),
        scope: CoroutineScope? = null,
        prober: ChannelGate.Prober = ChannelGate.Prober { false },
        connectivityJudge: ConnectivityJudge = ConnectivityJudge { ConnectivityJudge.Verdict.Online },
        delayFn: suspend (Long) -> Unit = { delay(it) },
    ): DefaultNetworkGateway {
        val tracker = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
        val cooldownSource =
            DefaultEgressCooldownSource(
                FakeRateLimitRepository(),
                tracker,
                clock,
                backendSnapshotProvider = { BackendRateLimitTracker.Snapshot() },
            )
        return DefaultNetworkGateway(
            cooldownSource = cooldownSource,
            monotonicClock = clock,
            reporter = reporter,
            scope = scope,
            channelProber = prober,
            connectivityJudge = connectivityJudge,
            delayFn = delayFn,
        )
    }

    private fun egress(
        host: String,
        group: String = "group:$host",
        source: NetworkSource = NetworkSource.UpdateCheck,
    ): NetworkEgress =
        NetworkEgress(
            host = host,
            credentialGroup = group,
            trafficClass = NetworkTrafficClass.Metadata,
            source = source,
        )

    private companion object {
        val CONTEXT = NetworkAttemptContext(operationId = "op-gate", owner = "tests", attemptId = "a1")
    }
}
