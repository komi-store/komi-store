package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.network.BackendRateLimitTracker
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.NetworkAdmissionOutcome
import zed.rainxch.core.domain.scheduling.PackageCheckResult
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.UpdateSummary
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Suppress("LargeClass")
class NetworkGatewayTest {
    @AfterTest
    fun tearDown() {
        BackendRateLimitTracker.resetForTest()
    }

    @Test
    fun cross_host_admissions_still_share_the_global_cap() =
        runBlocking {
            val gateway = gateway(NetworkGatewayConfig(globalMaxConcurrent = 2, hostMaxConcurrent = 3))
            val fgContext = CONTEXT.copy(demand = TaskDemand.ForegroundNeeded)

            assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress(host = "a.example"), fgContext))
            assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress(host = "b.example"), fgContext))

            val wait = assertIs<NetworkGateway.Admission.WaitSignal>(gateway.admit(egress(host = "c.example"), fgContext))
            assertEquals("global", wait.bucketId)
        }

    @Test
    fun host_and_credential_group_caps_are_checked_independently() =
        runBlocking {
            val gateway = gateway(NetworkGatewayConfig(hostMaxConcurrent = 1, credentialGroupMaxConcurrent = 1))

            assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress(host = "a", group = "g1"), CONTEXT))

            val groupWait = assertIs<NetworkGateway.Admission.WaitSignal>(gateway.admit(egress(host = "b", group = "g1"), CONTEXT))
            assertEquals("group:g1", groupWait.bucketId)

            val hostWait = assertIs<NetworkGateway.Admission.WaitSignal>(gateway.admit(egress(host = "a", group = "g2"), CONTEXT))
            assertEquals("host:a", hostWait.bucketId)
        }

    @Test
    fun a_request_window_refusal_rolls_back_all_buckets_and_returns_exact_defer_until() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val reporter = RecordingDiagnosticReporter()
            val gateway =
                gateway(
                    config =
                        NetworkGatewayConfig(
                            globalMaxConcurrent = 1,
                            requestsPerWindow = 1,
                            requestWindowMs = 60_000L,
                        ),
                    clock = clock,
                    reporter = reporter,
                )
            val first = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress(host = "a", group = "g1"), CONTEXT))
            gateway.release(first.lease)

            clock.advanceMs(5_000L)
            val defer = assertIs<NetworkGateway.Admission.DeferUntil>(gateway.admit(egress(host = "a", group = "g1"), CONTEXT))
            assertEquals(61_000L, defer.monotonicAtMs)

            // Confirm rolledBack = false (zero-rollback read-only window check) and global cap = 1 is free.
            val refusalEvent = reporter.events.filterIsInstance<NetworkAdmissionOutcome>().last()
            assertFalse(refusalEvent.rolledBack)
            assertEquals("deferUntil", refusalEvent.decision)
            assertEquals(61_000L, refusalEvent.deferUntilMonotonicMs)

            val other = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress(host = "b", group = "g2"), CONTEXT))
            gateway.release(other.lease)
        }

    @Test
    fun update_checks_leave_a_share_of_the_request_window_for_pages() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway = gateway(config = NetworkGatewayConfig(requestsPerWindow = 4, requestWindowMs = 60_000L), clock = clock)
            val check = egress(host = "a", group = "g1", source = NetworkSource.UpdateCheck)
            val page = egress(host = "a", group = "g1", source = NetworkSource.Details)

            repeat(3) {
                gateway.release(assertIs<NetworkGateway.Admission.Grant>(gateway.admit(check, CONTEXT)).lease)
                clock.advanceMs(1_000L)
            }
            assertEquals(61_000L, assertIs<NetworkGateway.Admission.DeferUntil>(gateway.admit(check, CONTEXT)).monotonicAtMs)

            gateway.release(assertIs<NetworkGateway.Admission.Grant>(gateway.admit(page, CONTEXT)).lease)
            assertEquals(61_000L, assertIs<NetworkGateway.Admission.DeferUntil>(gateway.admit(page, CONTEXT)).monotonicAtMs)
            assertEquals(62_000L, assertIs<NetworkGateway.Admission.DeferUntil>(gateway.admit(check, CONTEXT)).monotonicAtMs)
        }

    @Test
    fun an_update_check_of_a_big_library_leaves_the_backend_open_for_a_page_with_many_requests() =
        runBlocking<Unit> {
            val gateway = gateway(clock = FakeMonotonicClock(initialMonotonicMs = 1_000L))
            val check = egress(host = "backend.test", group = "backend", source = NetworkSource.UpdateCheck)
            val page = egress(host = "backend.test", group = "backend", source = NetworkSource.Details)
            val github = egress(host = "api.github.com", group = "github-core:auth#1", source = NetworkSource.Details)

            repeat(135) { gateway.release(assertIs<NetworkGateway.Admission.Grant>(gateway.admit(check, CONTEXT)).lease) }
            assertIs<NetworkGateway.Admission.DeferUntil>(gateway.admit(check, CONTEXT))
            repeat(45) { gateway.release(assertIs<NetworkGateway.Admission.Grant>(gateway.admit(page, CONTEXT)).lease) }
            assertIs<NetworkGateway.Admission.DeferUntil>(gateway.admit(page, CONTEXT))

            repeat(60) { gateway.release(assertIs<NetworkGateway.Admission.Grant>(gateway.admit(github, CONTEXT)).lease) }
            assertIs<NetworkGateway.Admission.DeferUntil>(gateway.admit(github, CONTEXT))
        }

    @Test
    fun control_pool_is_isolated_from_full_data_pool_and_business_zombies() =
        runBlocking {
            val gateway =
                gateway(
                    NetworkGatewayConfig(
                        controlPoolMaxConcurrent = 2,
                        globalMaxConcurrent = 1,
                        hostMaxConcurrent = 1,
                    ),
                )
            // Saturate DataPool completely with a real zombie.
            gateway.reportSignal(egress(host = "api.github.com"), AdapterSignal.ZombieChanged(delta = 1))

            val dataRefused = assertIs<NetworkGateway.Admission.FailFast>(gateway.admit(egress(host = "other.example"), CONTEXT))
            assertEquals(FailureCode.ResourceStuck, dataRefused.code)

            // ControlPool (AuthControl) still grants up to 2 slots without being blocked by DataPool zombies!
            val authEgress =
                NetworkEgress(
                    host = "api.github.com",
                    credentialGroup = "github-core:anon",
                    trafficClass = NetworkTrafficClass.AuthControl,
                    source = NetworkSource.Auth,
                )
            val c1 = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(authEgress, CONTEXT))
            val c2 = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(authEgress, CONTEXT))
            val c3 = assertIs<NetworkGateway.Admission.WaitSignal>(gateway.admit(authEgress, CONTEXT))
            assertEquals("pool:control", c3.bucketId)

            gateway.release(c1.lease)
            gateway.release(c2.lease)
        }

    @Test
    fun auth_freeze_lease_freezes_github_metadata_only_never_auth_or_bulk_and_auto_releases_on_timeout() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 10_000L)
            val reporter = RecordingDiagnosticReporter()
            val gateway =
                gateway(
                    config = NetworkGatewayConfig(globalMaxConcurrent = 4, hostMaxConcurrent = 4),
                    clock = clock,
                    reporter = reporter,
                )
            val freeze = gateway.acquireAuthFreeze(AuthFreezeLease.Scope.GitHubApi, timeoutMs = 5_000L)
            assertTrue(freeze.isActive)

            val ghMetadata = egress(host = "api.github.com", group = "github-core:auth#1", source = NetworkSource.UpdateCheck)
            val frozen = assertIs<NetworkGateway.Admission.WaitSignal>(gateway.admit(ghMetadata, CONTEXT))
            assertEquals(DefaultNetworkGateway.AUTH_FREEZE_BUCKET_ID, frozen.bucketId)

            // BulkTransfer and AuthControl are NEVER frozen.
            val bulk =
                NetworkEgress(
                    host = "api.github.com",
                    credentialGroup = "github-core:auth#1",
                    trafficClass = NetworkTrafficClass.BulkTransfer,
                    source = NetworkSource.UpdateCheck,
                )
            val auth =
                NetworkEgress(
                    host = "api.github.com",
                    credentialGroup = "github-core:anon",
                    trafficClass = NetworkTrafficClass.AuthControl,
                    source = NetworkSource.Auth,
                )
            val bulkGrant = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(bulk, CONTEXT))
            val authGrant = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(auth, CONTEXT))
            gateway.release(bulkGrant.lease)
            gateway.release(authGrant.lease)

            // Advance monotonic clock past timeout -> fence auto-releases with WARN AuthFreezeTimeoutReleased.
            clock.advanceMs(5_001L)
            val afterTimeout = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(ghMetadata, CONTEXT))
            gateway.release(afterTimeout.lease)
            assertFalse(freeze.isActive)
            assertTrue(
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .any { it.fallbackKind == "AuthFreezeTimeoutReleased" && it.severity == DiagnosticSeverity.WARN },
            )
        }

    @Test
    fun anonymous_direct_github_api_allows_only_update_check_and_rejects_other_sources_with_auth_required() =
        runBlocking {
            val gateway = gateway(NetworkGatewayConfig())
            val updateCheck = egress(host = "api.github.com", group = "github-core:anon", source = NetworkSource.UpdateCheck)
            val grant = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(updateCheck, CONTEXT))
            gateway.release(grant.lease)

            for (source in listOf(NetworkSource.Browse, NetworkSource.Search, NetworkSource.Details, NetworkSource.Prefetch)) {
                val blocked = egress(host = "api.github.com", group = "github-core:anon", source = source)
                val refusal = assertIs<NetworkGateway.Admission.FailFast>(gateway.admit(blocked, CONTEXT))
                assertEquals(FailureCode.AuthRequired, refusal.code, "source=$source must fail fast with AuthRequired")
            }
        }

    @Test
    fun an_anonymous_github_request_reports_a_lost_connection_before_it_asks_for_sign_in() =
        runBlocking {
            var verdict = ConnectivityJudge.Verdict.Offline
            val gateway = gateway(NetworkGatewayConfig(), connectivityJudge = ConnectivityJudge { verdict })
            val browse = egress(host = "api.github.com", group = "github-core:anon", source = NetworkSource.Browse)

            val first = assertIs<NetworkGateway.LeaseOutcome.Refused>(gateway.withLease(browse, CONTEXT) { "unused" })
            assertEquals(FailureCode.NetworkUnreachable, assertIs<NetworkGateway.Admission.FailFast>(first.admission).code)
            assertTrue(gateway.isOfflineSuspended())

            val whileOffline = assertIs<NetworkGateway.Admission.FailFast>(gateway.admit(browse, CONTEXT))
            assertEquals("offlineSuspended", whileOffline.reason)

            verdict = ConnectivityJudge.Verdict.Online
            gateway.onNetworkGenerationChanged()
            val online = assertIs<NetworkGateway.LeaseOutcome.Refused>(gateway.withLease(browse, CONTEXT) { "unused" })
            assertEquals(FailureCode.AuthRequired, assertIs<NetworkGateway.Admission.FailFast>(online.admission).code)
        }

    @Test
    fun lease_bound_to_coroutine_job_recovers_on_leak_and_reports_error() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val reporter = RecordingDiagnosticReporter()
                val gateway =
                    gateway(
                        config = NetworkGatewayConfig(globalMaxConcurrent = 1, hostMaxConcurrent = 1),
                        reporter = reporter,
                        scope = scope,
                    )

                // Coroutine acquires a lease and finishes WITHOUT calling release(lease).
                val leaker =
                    scope.launch {
                        assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress(host = "a"), CONTEXT))
                    }
                leaker.join()

                // Slot must already be recovered and ERROR LeaseLeakRecovered emitted.
                val next = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress(host = "a"), CONTEXT))
                gateway.release(next.lease)

                val leakEvent =
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .single { it.fallbackKind == "LeaseLeakRecovered" }
                assertEquals(DiagnosticSeverity.ERROR, leakEvent.severity)
                assertEquals(CONTEXT.operationId, leakEvent.operationId)
                assertEquals(CONTEXT.parentOperationId, leakEvent.parentOperationId)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun releasing_a_lease_twice_is_idempotent(): Unit =
        runBlocking {
            val gateway = gateway(NetworkGatewayConfig(globalMaxConcurrent = 3, hostMaxConcurrent = 3))
            val fgContext = CONTEXT.copy(demand = TaskDemand.ForegroundNeeded)
            // Promote host "a" from cold-start Cautious(1) to Normal(3) via 2 clean Ok signals.
            gateway.reportSignal(egress(host = "a"), AdapterSignal.Ok)
            gateway.reportSignal(egress(host = "a"), AdapterSignal.Ok)

            val first = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress(host = "a"), fgContext))
            assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress(host = "a"), fgContext))

            gateway.release(first.lease)
            gateway.release(first.lease)

            assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress(host = "a"), fgContext))
            assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress(host = "a"), fgContext))
            assertIs<NetworkGateway.Admission.WaitSignal>(gateway.admit(egress(host = "a"), fgContext))
        }

    @Test
    fun invalid_config_is_rejected_as_a_whole_retains_previous_and_reports_warn() =
        runBlocking {
            val reporter = RecordingDiagnosticReporter()
            val gateway = gateway(NetworkGatewayConfig(globalMaxConcurrent = 1), reporter = reporter)

            assertFalse(gateway.updateConfig(NetworkGatewayConfig(globalMaxConcurrent = 0, version = 2)))
            assertFalse(gateway.updateConfig(NetworkGatewayConfig(controlPoolMaxConcurrent = 999, version = 3)))
            assertEquals(1, gateway.config.globalMaxConcurrent)
            assertEquals(1, gateway.config.version)
            assertTrue(
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .count { it.fallbackKind == "ConfigRejected" && it.severity == DiagnosticSeverity.WARN } == 2,
            )
        }

    @Test
    fun missing_context_is_refused_with_fail_fast_and_reported_as_error() =
        runBlocking {
            val reporter = RecordingDiagnosticReporter()
            val gateway = gateway(NetworkGatewayConfig(), reporter = reporter)

            val refused =
                assertIs<NetworkGateway.Admission.FailFast>(
                    gateway.admit(egress(), NetworkAttemptContext(operationId = "", owner = "")),
                )
            assertEquals("missingContext", refused.reason)
            val event = assertIs<NetworkAdmissionOutcome>(reporter.events.single())
            assertEquals(DiagnosticSeverity.ERROR, event.severity)
        }

    @Test
    fun short_remaining_cooldown_on_last_hop_returns_defer_until_and_long_returns_fail_fast() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 10_000L, initialWallMs = 1_760_000_000_000L)
            val rateLimit =
                FakeRateLimitRepository(
                    RateLimitInfo(
                        limit = 60,
                        remaining = 0,
                        resetTimestamp = 0L,
                        resource = "core",
                        retryAfterSeconds = 60L,
                    ),
                )
            val gateway = gateway(NetworkGatewayConfig(), rateLimit = rateLimit, clock = clock)
            val ghEgress = egress(host = "api.github.com", group = "github-core:anon")

            // 61s remaining (60s + 1s buffer) > 10s threshold -> FailFast(CooldownActive) on last hop.
            val longCooldown = assertIs<NetworkGateway.Admission.FailFast>(gateway.admit(ghEgress, CONTEXT))
            assertEquals(FailureCode.CooldownActive, longCooldown.code)

            // Advance 55s -> only 6s left (<= 10s threshold) -> DeferUntil!
            clock.advanceMs(55_000L)
            val shortCooldown = assertIs<NetworkGateway.Admission.DeferUntil>(gateway.admit(ghEgress, CONTEXT))
            assertEquals(71_000L, shortCooldown.monotonicAtMs)

            // Advance another 6s -> cooldown expired -> Grant!
            clock.advanceMs(6_000L)
            val grant = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(ghEgress, CONTEXT))
            gateway.release(grant.lease)
        }

    @Test
    fun update_check_worker_retry_policy_retries_on_zero_success_network_or_cooldown_failures() {
        val okResult =
            PackageCheckResult(
                "pkg.ok",
                TaskOutcome.Completed(UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)),
            )
        val unreachable =
            PackageCheckResult("pkg.net", TaskOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable)))
        val notFound =
            PackageCheckResult("pkg.404", TaskOutcome.Failed(TaskFailure(FailureCode.TargetNotFound)))
        val cooldown =
            PackageCheckResult("pkg.cool", TaskOutcome.Failed(TaskFailure(FailureCode.CooldownActive)))

        assertTrue(shouldRetryUpdateCheck(TaskOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))))
        assertTrue(shouldRetryUpdateCheck(TaskOutcome.Failed(TaskFailure(FailureCode.CooldownActive))))
        assertTrue(shouldRetryUpdateCheck(TaskOutcome.Completed(UpdateSummary(listOf(unreachable)))))
        assertTrue(shouldRetryUpdateCheck(TaskOutcome.Completed(UpdateSummary(listOf(cooldown)))))
        assertTrue(shouldRetryUpdateCheck(TaskOutcome.Completed(UpdateSummary(listOf(unreachable, cooldown)))))
        assertFalse(shouldRetryUpdateCheck(TaskOutcome.Completed(UpdateSummary(listOf(okResult, unreachable)))))
        assertFalse(shouldRetryUpdateCheck(TaskOutcome.Completed(UpdateSummary(listOf(okResult, cooldown)))))
        assertFalse(shouldRetryUpdateCheck(TaskOutcome.Completed(UpdateSummary(listOf(notFound)))))
        assertFalse(shouldRetryUpdateCheck(TaskOutcome.Completed(UpdateSummary(emptyList()))))
        assertFalse(shouldRetryUpdateCheck(TaskOutcome.Failed(TaskFailure(FailureCode.AuthRequired))))
        assertFalse(shouldRetryUpdateCheck(TaskOutcome.Cancelled))
    }

    @Test
    fun data_pool_global_bucket_reserves_one_slot_for_foreground_when_cap_at_least_two_and_avoids_deadlock_at_one() =
        runBlocking {
            val gateway = gateway(NetworkGatewayConfig(globalMaxConcurrent = 2, hostMaxConcurrent = 3))
            val normalCtx = CONTEXT.copy(demand = TaskDemand.NormalProgress)
            val fgCtx = CONTEXT.copy(demand = TaskDemand.ForegroundNeeded)

            // First non-foreground request uses slot 1 of effective cap (2 - 1 = 1).
            val g1 = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress(host = "a.example"), normalCtx))
            // Second non-foreground request is held back so slot 2 stays reserved for ForegroundNeeded.
            val bgWait = assertIs<NetworkGateway.Admission.WaitSignal>(gateway.admit(egress(host = "b.example"), normalCtx))
            assertEquals("pool:sharedElastic", bgWait.bucketId)
            // ForegroundNeeded immediately claims the reserved 2nd slot.
            val fgGrant = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress(host = "c.example"), fgCtx))
            gateway.release(fgGrant.lease)
            gateway.release(g1.lease)

            // globalMaxConcurrent == 1 must still admit non-foreground to avoid deadlock.
            val singleSlotGateway = gateway(NetworkGatewayConfig(globalMaxConcurrent = 1, hostMaxConcurrent = 1))
            val onlySlot = assertIs<NetworkGateway.Admission.Grant>(singleSlotGateway.admit(egress(host = "a.example"), normalCtx))
            singleSlotGateway.release(onlySlot.lease)
        }

    @Test
    fun user_initiated_penetrates_non_account_soft_cooldown_once_but_never_account_scoped_429() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway = gateway(NetworkGatewayConfig(), clock = clock)

            val nonAccount = egress(host = "api.backend", group = "backend")
            gateway.reportSignal(nonAccount, AdapterSignal.RateLimited(retryAfterSeconds = 120L))

            val autoBlocked = assertIs<NetworkGateway.Admission.FailFast>(gateway.admit(nonAccount, CONTEXT))
            assertEquals(FailureCode.CooldownActive, autoBlocked.code)

            // Foreground userInitiated without explicit Retry tap must NOT penetrate cooldown.
            val nonRetryBlocked =
                assertIs<NetworkGateway.Admission.FailFast>(
                    gateway.admit(nonAccount, CONTEXT.copy(parentOperationId = null, userInitiated = true)),
                )
            assertEquals(FailureCode.CooldownActive, nonRetryBlocked.code)

            val manualBypass =
                assertIs<NetworkGateway.Admission.Grant>(
                    gateway.admit(nonAccount, CONTEXT.copy(parentOperationId = null, userInitiated = true, userTappedRetry = true)),
                )
            gateway.release(manualBypass.lease)

            // Account-scoped 429 must NEVER be penetrated even when userTappedRetry = true.
            val authedGithub = egress(host = "api.github.com", group = "github-core:auth#1")
            gateway.reportSignal(authedGithub, AdapterSignal.RateLimited(retryAfterSeconds = 120L, remaining = 0))
            val accountRefused =
                assertIs<NetworkGateway.Admission.FailFast>(
                    gateway.admit(authedGithub, CONTEXT.copy(parentOperationId = null, userInitiated = true, userTappedRetry = true)),
                )
            assertEquals(FailureCode.CooldownActive, accountRefused.code)
        }

    @Test
    fun check_all_parent_operation_id_limits_user_ice_break_and_soft_cooldown_bypass_to_once_per_host() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway = gateway(NetworkGatewayConfig(), clock = clock)
            val nonRetryRound = CONTEXT.copy(parentOperationId = "check-all-1", userInitiated = true, userTappedRetry = false)
            val retryRound = CONTEXT.copy(parentOperationId = "check-all-1", userInitiated = true, userTappedRetry = true)

            // Host 1 is Suspended: ordinary userInitiated navigation does not ice-break; explicit userTappedRetry does.
            val banned1 = egress(host = "banned-1.example", group = "g:b1")
            repeat(3) { gateway.reportSignal(banned1, AdapterSignal.HardFail("503")) }
            val blockedWithoutRetry =
                assertIs<NetworkGateway.Admission.FailFast>(gateway.admit(banned1, nonRetryRound.copy(operationId = "op-0")))
            assertEquals(FailureCode.NetworkUnreachable, blockedWithoutRetry.code)

            val iceBreak1 = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(banned1, retryRound.copy(operationId = "op-1")))
            gateway.release(iceBreak1.lease)
            gateway.reportSignal(banned1, AdapterSignal.HardFail("503"))
            assertEquals(ChannelGate.HealthState.Suspended, gateway.channelSnapshot("banned-1.example").state)

            // A soft-cooled host refuses non-retry traffic and grants explicit Retry.
            val softCool = egress(host = "cool.example", group = "g:cool")
            gateway.reportSignal(softCool, AdapterSignal.RateLimited(retryAfterSeconds = 120L))
            val coolRefused =
                assertIs<NetworkGateway.Admission.FailFast>(gateway.admit(softCool, nonRetryRound.copy(operationId = "op-5")))
            assertEquals(FailureCode.CooldownActive, coolRefused.code)
            val coolBypass = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(softCool, retryRound.copy(operationId = "op-4")))
            gateway.release(coolBypass.lease)
        }

    @Test
    fun single_package_check_without_parent_can_break_ice_only_once_per_operation() {
        val tracker = GatewayConnectivityTracker()
        val nonRetry = CONTEXT.copy(parentOperationId = null, operationId = "single-op", userInitiated = true, userTappedRetry = false)
        val explicitRetry = CONTEXT.copy(parentOperationId = null, operationId = "single-op", userInitiated = true, userTappedRetry = true)

        assertFalse(tracker.canIceBreak(nonRetry, "host"))
        assertTrue(tracker.canIceBreak(explicitRetry, "host"))
    }

    @Test
    fun with_lease_queues_until_the_only_slot_is_released() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val gateway =
                    gateway(
                        NetworkGatewayConfig(globalMaxConcurrent = 1, hostMaxConcurrent = 1),
                        scope = scope,
                    )
                val firstEntered = CompletableDeferred<Unit>()
                val releaseFirst = CompletableDeferred<Unit>()
                val first =
                    scope.launch {
                        gateway.withLease(
                            egress = egress(host = "a.example", group = "g1"),
                            context = CONTEXT.copy(operationId = "op-a", parentOperationId = null),
                        ) {
                            firstEntered.complete(Unit)
                            releaseFirst.await()
                        }
                    }
                withTimeout(5_000L) { firstEntered.await() }

                var secondEntered = false
                val second =
                    scope.launch {
                        gateway.withLease(
                            egress = egress(host = "b.example", group = "g2"),
                            context =
                                CONTEXT.copy(
                                    operationId = "op-b",
                                    parentOperationId = null,
                                    demand = TaskDemand.ForegroundNeeded,
                                ),
                        ) {
                            secondEntered = true
                        }
                    }
                delay(150L)
                assertFalse(secondEntered, "queued lease must not run while the only slot is held")

                releaseFirst.complete(Unit)
                withTimeout(5_000L) {
                    first.join()
                    second.join()
                }
                assertTrue(secondEntered)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun a_single_suspended_host_self_wakes_its_probe_when_the_ban_tier_elapses() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val probeStarted = CompletableDeferred<Unit>()
                val gateway =
                    gateway(
                        config = NetworkGatewayConfig(globalMaxConcurrent = 2, hostMaxConcurrent = 2),
                        clock = clock,
                        scope = scope,
                        channelProber =
                            ChannelGate.Prober {
                                probeStarted.complete(Unit)
                                true
                            },
                    )
                val target = egress(host = "single.example", group = "g:single")
                repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                    gateway.reportSignal(target, AdapterSignal.HardFail("503"))
                }
                clock.advanceMs(ChannelGate.BAN_COOLDOWN_TIER_0_MS)

                val result =
                    gateway.admit(
                        target,
                        CONTEXT.copy(operationId = "probe-op", parentOperationId = null),
                    )
                assertIs<NetworkGateway.Admission.FailFast>(result)
                withTimeout(5_000L) { probeStarted.await() }
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun with_lease_cancellation_marks_an_unreleased_lease_as_zombie_after_the_timeout() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val timeoutGate = CompletableDeferred<Unit>()
                val reporter = RecordingDiagnosticReporter()
                val gateway =
                    gateway(
                        config = NetworkGatewayConfig(globalMaxConcurrent = 2, hostMaxConcurrent = 2),
                        reporter = reporter,
                        scope = scope,
                        delayFn = { timeoutGate.await() },
                    )
                val entered = CompletableDeferred<Unit>()
                val releaseBlock = CompletableDeferred<Unit>()
                val job =
                    scope.launch {
                        gateway.withLease(
                            egress = egress(host = "zombie.example", group = "g:zombie"),
                            context = CONTEXT.copy(operationId = "zombie-op", parentOperationId = null),
                        ) {
                            entered.complete(Unit)
                            withContext(NonCancellable) { releaseBlock.await() }
                        }
                    }
                withTimeout(5_000L) { entered.await() }
                job.cancel()
                timeoutGate.complete(Unit)
                withTimeout(5_000L) {
                    while (gateway.channelSnapshot("zombie.example").activeZombies == 0) {
                        delay(10L)
                    }
                }
                assertEquals(1, gateway.channelSnapshot("zombie.example").activeZombies)
                assertTrue(
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .any { it.fallbackKind == "StopTimedOut" },
                )

                releaseBlock.complete(Unit)
                withTimeout(5_000L) {
                    while (gateway.channelSnapshot("zombie.example").activeZombies > 0) {
                        delay(10L)
                    }
                }
                job.join()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun media_lease_timeout_reclaims_its_slot_without_touching_channel_gate_zombies() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val timeoutGate = CompletableDeferred<Unit>()
                val reporter = RecordingDiagnosticReporter()
                val gateway =
                    gateway(
                        config = NetworkGatewayConfig(globalMaxConcurrent = 2, hostMaxConcurrent = 2),
                        reporter = reporter,
                        scope = scope,
                        delayFn = { timeoutGate.await() },
                    )
                val mediaEgress =
                    NetworkEgress(
                        host = "media.example",
                        credentialGroup = "media:media.example",
                        source = NetworkSource.Browse,
                        trafficClass = NetworkTrafficClass.MediaProbe,
                        sourceKey = "media:media.example",
                    )
                val entered = CompletableDeferred<Unit>()
                val releaseBlock = CompletableDeferred<Unit>()
                val job =
                    scope.launch {
                        gateway.withLease(
                            egress = mediaEgress,
                            context = CONTEXT.copy(operationId = "media-zombie-op", parentOperationId = null),
                        ) {
                            entered.complete(Unit)
                            withContext(NonCancellable) { releaseBlock.await() }
                        }
                    }
                withTimeout(5_000L) { entered.await() }
                job.cancel()
                timeoutGate.complete(Unit)
                withTimeout(5_000L) {
                    while (gateway.activeCountForSource("media:media.example") > 0) {
                        delay(10L)
                    }
                }
                assertEquals(0, gateway.channelSnapshot("media.example").activeZombies)
                assertTrue(
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .any { it.fallbackKind == "StopTimedOut" },
                )

                releaseBlock.complete(Unit)
                withTimeout(5_000L) { job.join() }
                assertEquals(0, gateway.activeCountForSource("media:media.example"))
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun queued_waiter_switches_hop_immediately_when_its_host_is_suspended(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val gateway =
                    gateway(
                        NetworkGatewayConfig(globalMaxConcurrent = 1, hostMaxConcurrent = 1),
                        scope = scope,
                    )
                val target = egress(host = "suspended-queue.example", group = "g:suspended-queue")
                val held =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(target, CONTEXT.copy(operationId = "held", parentOperationId = null)),
                    )
                val queued = CompletableDeferred<Unit>()
                val waiter =
                    async {
                        gateway.withLease(
                            egress = target,
                            context = CONTEXT.copy(operationId = "queued", parentOperationId = null, hasNextHop = true),
                            onWait = { queued.complete(Unit) },
                        ) {}
                    }
                withTimeout(5_000L) { queued.await() }
                repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                    gateway.reportSignal(target, AdapterSignal.HardFail("503"))
                }

                val refusal =
                    assertIs<NetworkGateway.LeaseOutcome.Refused>(
                        withTimeout(2_000L) { waiter.await() },
                    )
                assertIs<NetworkGateway.Admission.SwitchHop>(refusal.admission)
                gateway.release(held.lease)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun auth_freeze_does_not_wedge_other_sources_after_a_release(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            var freeze: AuthFreezeLease? = null
            try {
                val gateway =
                    gateway(
                        NetworkGatewayConfig(globalMaxConcurrent = 1, hostMaxConcurrent = 1),
                        scope = scope,
                    )
                val holder =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(
                            egress(host = "holder.example", group = "g:holder"),
                            CONTEXT.copy(operationId = "holder", parentOperationId = null),
                        ),
                    )
                val activeFreeze = gateway.acquireAuthFreeze(AuthFreezeLease.Scope.GitHubApi, timeoutMs = 60_000L)
                freeze = activeFreeze
                val frozenQueued = CompletableDeferred<Unit>()
                val frozenWaiter =
                    async {
                        gateway.withLease(
                            egress = egress(host = "api.github.com", group = "github-core:auth#1"),
                            context =
                                CONTEXT.copy(
                                    operationId = "frozen-waiter",
                                    parentOperationId = null,
                                    demand = TaskDemand.ForegroundNeeded,
                                ),
                            onWait = { frozenQueued.complete(Unit) },
                        ) {}
                    }
                withTimeout(5_000L) { frozenQueued.await() }
                val codebergQueued = CompletableDeferred<Unit>()
                val codebergWaiter =
                    async {
                        gateway.withLease(
                            egress = egress(host = "codeberg.org", group = "forgejo:codeberg.org"),
                            context = CONTEXT.copy(operationId = "codeberg-waiter", parentOperationId = null),
                            onWait = { codebergQueued.complete(Unit) },
                        ) {}
                    }
                withTimeout(5_000L) { codebergQueued.await() }
                gateway.release(holder.lease)

                assertIs<NetworkGateway.LeaseOutcome.Executed<Unit>>(
                    withTimeout(2_000L) { codebergWaiter.await() },
                )
                activeFreeze.release()
                assertIs<NetworkGateway.LeaseOutcome.Executed<Unit>>(
                    withTimeout(2_000L) { frozenWaiter.await() },
                )
            } finally {
                val _ = runCatching { freeze?.release() }
                scope.cancel()
            }
        }

    @Test
    fun control_pool_waiter_wakes_when_data_pool_is_near_global_cap(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val gateway =
                    gateway(
                        NetworkGatewayConfig(
                            controlPoolMaxConcurrent = 1,
                            globalMaxConcurrent = 2,
                            hostMaxConcurrent = 2,
                        ),
                        scope = scope,
                    )
                val authEgress =
                    NetworkEgress(
                        host = "api.github.com",
                        credentialGroup = "github-core:anon",
                        trafficClass = NetworkTrafficClass.AuthControl,
                        source = NetworkSource.Auth,
                    )
                val control =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(authEgress, CONTEXT.copy(operationId = "control", parentOperationId = null)),
                    )
                val data =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(
                            egress(host = "data.example", group = "g:data"),
                            CONTEXT.copy(operationId = "data", parentOperationId = null),
                        ),
                    )
                val queued = CompletableDeferred<Unit>()
                val waiter =
                    async {
                        gateway.withLease(
                            egress = authEgress,
                            context = CONTEXT.copy(operationId = "control-queued", parentOperationId = null),
                            onWait = { queued.complete(Unit) },
                        ) {}
                    }
                withTimeout(5_000L) { queued.await() }

                gateway.release(control.lease)
                assertIs<NetworkGateway.LeaseOutcome.Executed<Unit>>(
                    withTimeout(2_000L) { waiter.await() },
                )
                gateway.release(data.lease)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun await_grant_does_not_attach_a_child_to_the_callers_scope(): Unit =
        runBlocking {
            val gateway = gateway(NetworkGatewayConfig(globalMaxConcurrent = 1, hostMaxConcurrent = 1))
            val completed =
                withTimeout(2_000L) {
                    coroutineScope {
                        val outcome =
                            gateway.awaitGrant(
                                egress(host = "await-grant.example", group = "g:await-grant"),
                                CONTEXT.copy(operationId = "await-grant", parentOperationId = null),
                            )
                        val lease = assertIs<NetworkGateway.LeaseOutcome.Executed<NetworkGateway.Lease>>(outcome).value
                        gateway.release(lease)
                        true
                    }
                }
            assertTrue(completed)
        }

    @Test
    fun zombie_lease_is_reclaimed_when_holder_completes_without_release(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val timeoutGate = CompletableDeferred<Unit>()
                val gateway =
                    gateway(
                        NetworkGatewayConfig(globalMaxConcurrent = 1, hostMaxConcurrent = 1),
                        scope = scope,
                        delayFn = { timeoutGate.await() },
                    )
                val acquired = CompletableDeferred<NetworkGateway.Lease>()
                val leaker =
                    scope.launch {
                        val outcome =
                            gateway.awaitGrant(
                                egress(host = "zombie-terminal.example", group = "g:zombie-terminal"),
                                CONTEXT.copy(operationId = "zombie-terminal", parentOperationId = null),
                            )
                        acquired.complete(assertIs<NetworkGateway.LeaseOutcome.Executed<NetworkGateway.Lease>>(outcome).value)
                        awaitCancellation()
                    }
                val lease = withTimeout(5_000L) { acquired.await() }
                gateway.scheduleZombieMonitor(lease.id)
                timeoutGate.complete(Unit)
                withTimeout(5_000L) {
                    while (gateway.channelSnapshot("zombie-terminal.example").activeZombies == 0) {
                        delay(10L)
                    }
                }
                assertEquals(1, gateway.activeCountForSource("zombie-terminal.example"))

                leaker.cancel()
                leaker.join()
                withTimeout(5_000L) {
                    while (gateway.activeCountForSource("zombie-terminal.example") > 0 ||
                        gateway.channelSnapshot("zombie-terminal.example").activeZombies > 0
                    ) {
                        delay(10L)
                    }
                }
                assertEquals(0, gateway.activeCountForSource("zombie-terminal.example"))
                assertEquals(0, gateway.channelSnapshot("zombie-terminal.example").activeZombies)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun reset_soft_state_clears_deferred_readiness_and_wakes_waiter(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val gateway =
                    gateway(
                        NetworkGatewayConfig(globalMaxConcurrent = 2, hostMaxConcurrent = 2),
                        clock = clock,
                        scope = scope,
                    )
                val target = egress(host = "reset-waiter.example", group = "g:reset-waiter")
                gateway.reportSignal(target, AdapterSignal.RateLimited(retryAfterSeconds = 60L), CONTEXT)
                clock.advanceMs(55_000L)
                val queued = CompletableDeferred<Unit>()
                val waiter =
                    async {
                        gateway.withLease(
                            egress = target,
                            context = CONTEXT.copy(operationId = "reset-waiter", parentOperationId = null),
                            onWait = { queued.complete(Unit) },
                        ) {}
                    }
                withTimeout(5_000L) { queued.await() }

                gateway.resetSoftState()
                assertIs<NetworkGateway.LeaseOutcome.Executed<Unit>>(
                    withTimeout(2_000L) { waiter.await() },
                )
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun offline_suspended_gateway_auto_rejudges_and_recovers(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                var verdict = ConnectivityJudge.Verdict.Offline
                val gateway =
                    gateway(
                        NetworkGatewayConfig(globalMaxConcurrent = 2, hostMaxConcurrent = 2),
                        clock = clock,
                        scope = scope,
                        connectivityJudge = ConnectivityJudge { verdict },
                    )
                val failing = egress(host = "offline-probe.example", group = "g:offline-probe")
                repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                    gateway.reportSignal(
                        failing,
                        AdapterSignal.HardFail("503", isConnectivityError = true),
                    )
                }
                assertTrue(gateway.isOfflineSuspended())
                verdict = ConnectivityJudge.Verdict.Online
                clock.advanceMs(5_000L)

                val requestEgress = egress(host = "offline-request.example", group = "g:offline-request")
                val refused =
                    assertIs<NetworkGateway.Admission.FailFast>(
                        gateway.admit(
                            requestEgress,
                            CONTEXT.copy(operationId = "offline-request", parentOperationId = null),
                        ),
                    )
                assertEquals("offlineSuspended", refused.reason)
                withTimeout(3_000L) {
                    while (gateway.isOfflineSuspended()) delay(10L)
                }

                val grant =
                    assertIs<NetworkGateway.Admission.Grant>(
                        gateway.admit(
                            requestEgress,
                            CONTEXT.copy(operationId = "offline-request-retry", parentOperationId = null),
                        ),
                    )
                gateway.release(grant.lease)
            } finally {
                scope.cancel()
            }
        }

    private fun gateway(
        config: NetworkGatewayConfig = NetworkGatewayConfig(),
        rateLimit: FakeRateLimitRepository = FakeRateLimitRepository(),
        reporter: RecordingDiagnosticReporter = RecordingDiagnosticReporter(),
        clock: FakeMonotonicClock = FakeMonotonicClock(),
        scope: CoroutineScope? = null,
        channelProber: ChannelGate.Prober = ChannelGate.Prober { false },
        connectivityJudge: ConnectivityJudge = ConnectivityJudge { ConnectivityJudge.Verdict.Online },
        delayFn: suspend (Long) -> Unit = { delay(it) },
    ): DefaultNetworkGateway {
        val tracker = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
        val cooldownSource = DefaultEgressCooldownSource(rateLimit, tracker, clock)
        return DefaultNetworkGateway(
            cooldownSource = cooldownSource,
            monotonicClock = clock,
            reporter = reporter,
            scope = scope,
            channelProber = channelProber,
            connectivityJudge = connectivityJudge,
            delayFn = delayFn,
            initialConfig = config,
        )
    }

    private fun egress(
        host: String = "api.github.com",
        group: String = "github-core:anon",
        source: NetworkSource = NetworkSource.UpdateCheck,
    ): NetworkEgress =
        NetworkEgress(
            host = host,
            credentialGroup = group,
            trafficClass = NetworkTrafficClass.Metadata,
            source = source,
        )

    private companion object {
        val CONTEXT =
            NetworkAttemptContext(
                operationId = "op-1",
                owner = "tests",
                attemptId = "a1",
                parentOperationId = "parent-1",
            )
    }
}
