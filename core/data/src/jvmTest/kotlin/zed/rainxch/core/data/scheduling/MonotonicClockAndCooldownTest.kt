package zed.rainxch.core.data.scheduling

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import zed.rainxch.core.data.network.BackendRateLimitTracker
import zed.rainxch.core.data.network.BackgroundRequest
import zed.rainxch.core.data.network.interceptor.RateLimitInterceptor
import zed.rainxch.core.data.repository.RateLimitRepositoryImpl
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MonotonicClockAndCooldownTest {
    @AfterTest
    fun tearDown() {
        BackendRateLimitTracker.resetForTest()
    }

    @Test
    fun desktop_monotonic_clock_compensates_sleep_wake_jump_and_never_rewinds_on_backward_wall_clock() =
        runBlocking {
            var nanoNs = 1_000_000_000L
            var wallMs = 1_760_000_000_000L
            val jumps = mutableListOf<Long>()
            val clock =
                DesktopMonotonicClock(
                    nanoTimeSource = { nanoNs },
                    wallTimeSource = { wallMs },
                    onSleepWake = { jumps += it },
                )

            assertEquals(0L, clock.nowMs())

            // Normal progression.
            nanoNs += 2_000_000_000L
            wallMs += 2_000L
            assertEquals(2_000L, clock.nowMs())
            assertEquals(0L, clock.sleepWakeGeneration.value)

            // Backward wall-clock jump must never rewind monotonic time.
            nanoNs += 500_000_000L
            wallMs -= 120_000L
            assertEquals(2_500L, clock.nowMs())
            assertEquals(0L, clock.sleepWakeGeneration.value)

            // OS suspend: nanoTime froze while wall clock advanced by 120s (> 5s threshold).
            wallMs += 120_000L
            assertEquals(122_500L, clock.nowMs())
            assertEquals(1L, clock.sleepWakeGeneration.value)
            assertEquals(listOf(120_000L), jumps)
        }

    @Test
    fun gateway_observes_desktop_sleep_wake_compensation_increments_generation_and_reports_warn() =
        runBlocking {
            var nanoNs = 0L
            var wallMs = 1_760_000_000_000L
            val clock =
                DesktopMonotonicClock(
                    nanoTimeSource = { nanoNs },
                    wallTimeSource = { wallMs },
                )
            val reporter = RecordingDiagnosticReporter()
            val tracker = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
            val cooldownSource = DefaultEgressCooldownSource(FakeRateLimitRepository(), tracker, clock)
            val gateway =
                DefaultNetworkGateway(
                    cooldownSource = cooldownSource,
                    monotonicClock = clock,
                    reporter = reporter,
                )

            assertEquals(0L, gateway.networkGeneration)
            wallMs += 60_000L
            val decision = gateway.admit(UpdateEgress(tracker).backend(), CONTEXT)
            assertIs<NetworkGateway.Admission.Grant>(decision)
            gateway.release(decision.lease)

            assertEquals(1L, gateway.networkGeneration)
            val fallback =
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .single { it.fallbackKind == "SleepWakeCompensation" }
            assertEquals(DiagnosticSeverity.WARN, fallback.severity)
        }

    @Test
    fun rate_limit_duration_resolver_parses_rfc1123_date_and_enforces_priority() {
        val parsed = RateLimitDurationResolver.parseHttpDateEpochMs("Wed, 21 Oct 2015 07:28:00 GMT")
        assertEquals(1_445_412_480_000L, parsed)
        assertNull(RateLimitDurationResolver.parseHttpDateEpochMs("not-a-date"))
        assertNull(RateLimitDurationResolver.parseHttpDateEpochMs("Wed, 31 Feb 2015 07:28:00 GMT"))

        val retryAfterWins =
            RateLimitDurationResolver.resolve(
                retryAfterHeader = "120",
                resetEpochSeconds = 1_445_412_480L + 900L,
                httpDateHeader = "Wed, 21 Oct 2015 07:28:00 GMT",
                localWallNowMs = 0L,
                maxCooldownMs = RateLimitDurationResolver.GITHUB_MAX_COOLDOWN_MS,
            )
        assertEquals(121_000L, retryAfterWins.durationMs)
        assertEquals(RateLimitDurationResolver.Source.RetryAfterSeconds, retryAfterWins.source)
        assertFalse(retryAfterWins.wasClamped)

        val serverDateWins =
            RateLimitDurationResolver.resolve(
                resetEpochSeconds = 1_445_412_480L + 300L,
                httpDateHeader = "Wed, 21 Oct 2015 07:28:00 GMT",
                localWallNowMs = 1_000_000_000L,
                maxCooldownMs = RateLimitDurationResolver.GITHUB_MAX_COOLDOWN_MS,
            )
        assertEquals(301_000L, serverDateWins.durationMs)
        assertEquals(RateLimitDurationResolver.Source.ResetMinusServerDate, serverDateWins.source)
        assertFalse(serverDateWins.wasClamped)
    }

    @Test
    fun rate_limit_duration_resolver_enforces_min_and_max_clamps_and_missing_header_fallback() {
        val zeroRetryAfter =
            RateLimitDurationResolver.resolve(
                retryAfterSeconds = 0L,
                localWallNowMs = 1_760_000_000_000L,
                maxCooldownMs = RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS,
            )
        assertEquals(1_000L, zeroRetryAfter.durationMs)
        assertFalse(zeroRetryAfter.wasClamped)

        val fiveSecondsPadded =
            RateLimitDurationResolver.resolve(
                retryAfterSeconds = 5L,
                localWallNowMs = 1_760_000_000_000L,
                maxCooldownMs = RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS,
            )
        assertEquals(6_000L, fiveSecondsPadded.durationMs)
        assertFalse(fiveSecondsPadded.wasClamped)

        val githubCap =
            RateLimitDurationResolver.resolve(
                retryAfterSeconds = 9_999L,
                localWallNowMs = 1_760_000_000_000L,
                maxCooldownMs = RateLimitDurationResolver.GITHUB_MAX_COOLDOWN_MS,
            )
        assertEquals(RateLimitDurationResolver.GITHUB_MAX_COOLDOWN_MS, githubCap.durationMs)
        assertTrue(githubCap.wasClamped)

        val backendCap =
            RateLimitDurationResolver.resolve(
                retryAfterSeconds = 9_999L,
                localWallNowMs = 1_760_000_000_000L,
                maxCooldownMs = RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS,
            )
        assertEquals(RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS, backendCap.durationMs)
        assertTrue(backendCap.wasClamped)

        val missingOther =
            RateLimitDurationResolver.resolve(
                localWallNowMs = 1_760_000_000_000L,
                maxCooldownMs = RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS,
                isGithub = false,
            )
        assertEquals(RateLimitDurationResolver.MISSING_HEADERS_OTHER_FALLBACK_MS, missingOther.durationMs)
        assertEquals("missingHeaders", missingOther.clampReason)
        assertFalse(missingOther.stopAutoRetry)
    }

    @Test
    fun rate_limit_duration_resolver_backs_off_headerless_github_429_and_stops_auto_retry() {
        val githubHeaderless1 =
            RateLimitDurationResolver.resolve(
                localWallNowMs = 1_760_000_000_000L,
                maxCooldownMs = RateLimitDurationResolver.GITHUB_MAX_COOLDOWN_MS,
                isGithub = true,
                consecutiveHeaderlessAttempts = 1,
            )
        assertEquals(60_000L, githubHeaderless1.durationMs)
        assertFalse(githubHeaderless1.stopAutoRetry)

        val githubHeaderless4 =
            RateLimitDurationResolver.resolve(
                localWallNowMs = 1_760_000_000_000L,
                maxCooldownMs = RateLimitDurationResolver.GITHUB_MAX_COOLDOWN_MS,
                isGithub = true,
                consecutiveHeaderlessAttempts = 4,
            )
        assertEquals(480_000L, githubHeaderless4.durationMs)
        assertTrue(githubHeaderless4.stopAutoRetry)
    }

    @Test
    fun credential_generation_tracker_isolates_anon_and_auth_generations_for_github_and_forgejo() =
        runBlocking {
            val tokenStore = FakeTokenStore()
            val hostTokens = FakeHostTokenRepository()
            val tracker = CredentialGenerationTracker(tokenStore, hostTokens)

            assertEquals("github-core:anon", tracker.githubCredentialGroup())
            assertFalse(tracker.isGithubAuthenticated())
            assertEquals("forgejo:codeberg.org:anon", tracker.forgejoCredentialGroup("Codeberg.org"))

            tracker.applyGithubToken("gho_secret_1")
            assertEquals("github-core:auth#1", tracker.githubCredentialGroup())
            assertTrue(tracker.isGithubAuthenticated())

            // Same token does not bump generation.
            tracker.applyGithubToken("gho_secret_1")
            assertEquals("github-core:auth#1", tracker.githubCredentialGroup())

            // Rotated token bumps generation without leaking token content.
            tracker.applyGithubToken("gho_secret_2")
            assertEquals("github-core:auth#2", tracker.githubCredentialGroup())
            assertFalse(tracker.githubCredentialGroup().contains("gho_secret"))

            tracker.applyGithubToken(null)
            assertEquals("github-core:anon", tracker.githubCredentialGroup())

            hostTokens.set("codeberg.org", "cb_token_1")
            tracker.applyForgejoTokens(listOf(assertNotNull(hostTokens.get("codeberg.org"))))
            assertEquals("forgejo:codeberg.org:auth#1", tracker.forgejoCredentialGroup("codeberg.org"))

            hostTokens.set("codeberg.org", "cb_token_2")
            tracker.applyForgejoTokens(listOf(assertNotNull(hostTokens.get("codeberg.org"))))
            assertEquals("forgejo:codeberg.org:auth#2", tracker.forgejoCredentialGroup("codeberg.org"))
        }

    @Test
    fun egress_cooldown_source_aggregates_backend_and_github_and_isolates_old_anon_cooldown_after_login() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L, initialWallMs = 1_760_000_000_000L)
                val tokenStore = FakeTokenStore()
                val rateLimitRepo = FakeRateLimitRepository()
                val tracker = CredentialGenerationTracker(tokenStore, FakeHostTokenRepository(), scope = scope)
                val reporter = RecordingDiagnosticReporter()
                val cooldownSource = DefaultEgressCooldownSource(rateLimitRepo, tracker, clock, scope = scope)
                val gateway = DefaultNetworkGateway(cooldownSource, clock, reporter)
                val egressFactory = UpdateEgress(tracker)

                rateLimitRepo.updateRateLimit(RateLimitInfo(60, 0, 0L, "core", retryAfterSeconds = 9_999L))
                val anonRefused = assertIs<NetworkGateway.Admission.FailFast>(gateway.admit(egressFactory.github(), CONTEXT))
                assertEquals(FailureCode.CooldownActive, anonRefused.code)
                assertEquals(RateLimitDurationResolver.GITHUB_MAX_COOLDOWN_MS, anonRefused.retryAfterMs)
                assertTrue(
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .any { it.fallbackKind == "RateLimitClamped" && it.severity == DiagnosticSeverity.WARN },
                )

                tokenStore.setToken("gho_new_session")
                val authedDecision = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egressFactory.github(), CONTEXT))
                gateway.release(authedDecision.lease)

                BackendRateLimitTracker.updateSnapshotForTest(
                    BackendRateLimitTracker.Snapshot(
                        0,
                        retryAfterHeader = "120",
                        isRateLimited = true,
                        recordedAtEpochMs = clock.wallNowMs(),
                    ),
                )
                val backendSwitch =
                    assertIs<NetworkGateway.Admission.SwitchHop>(
                        gateway.admit(egressFactory.backend(), CONTEXT.copy(hasNextHop = true)),
                    )
                assertEquals(FailureCode.CooldownActive, backendSwitch.code)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun rate_limit_interceptor_and_backend_tracker_capture_retry_after_only_429() =
        runBlocking {
            val rateLimitRepo = FakeRateLimitRepository()
            val mockClient =
                HttpClient(
                    MockEngine {
                        respond(
                            content = """{"message":"too many requests"}""",
                            status = HttpStatusCode.TooManyRequests,
                            headers =
                                headersOf(
                                    HttpHeaders.RetryAfter to listOf("90"),
                                    HttpHeaders.Date to listOf("Wed, 21 Oct 2015 07:28:00 GMT"),
                                ),
                        )
                    },
                ) {
                    install(RateLimitInterceptor) {
                        rateLimitRepository = rateLimitRepo
                    }
                    expectSuccess = false
                }
            val backendMock =
                HttpClient(
                    MockEngine {
                        respond(
                            content = "",
                            status = HttpStatusCode.TooManyRequests,
                            headers =
                                headersOf(
                                    HttpHeaders.RetryAfter to listOf("75"),
                                    HttpHeaders.Date to listOf("Wed, 21 Oct 2015 07:28:00 GMT"),
                                ),
                        )
                    },
                ) {
                    expectSuccess = false
                }
            try {
                assertFailsWith<RateLimitException> {
                    mockClient.get("https://api.github.com/repos/a/b/releases")
                }
                val ghInfo = assertNotNull(rateLimitRepo.getCurrentRateLimit())
                assertEquals(90L, ghInfo.retryAfterSeconds)
                assertEquals("Wed, 21 Oct 2015 07:28:00 GMT", ghInfo.serverDateHeader)
                assertTrue(ghInfo.isExhausted)

                val backendResponse = backendMock.get("https://api.github-store.org/v1/releases/a/b")
                BackendRateLimitTracker.record(backendResponse)
                val snapshot = BackendRateLimitTracker.snapshot()
                assertTrue(snapshot.isRateLimited)
                assertEquals("75", snapshot.retryAfterHeader)
                assertEquals("Wed, 21 Oct 2015 07:28:00 GMT", snapshot.httpDateHeader)
            } finally {
                mockClient.close()
                backendMock.close()
            }
        }

    @Test
    fun backend_repo_cooldown_caches_monotonic_deadline_expires_without_rearming_and_is_thread_safe(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L, initialWallMs = 1_760_000_000_000L)
                val rateLimitRepo = FakeRateLimitRepository()
                val tracker = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
                val source = DefaultEgressCooldownSource(rateLimitRepo, tracker, clock, scope = scope)
                val backendEgress = UpdateEgress(tracker).backend()

                // Oversized Retry-After gets clamped to OTHER_MAX_COOLDOWN_MS (15m) -> deadline locks at 1_000 + 900_000.
                rateLimitRepo.updateRateLimit(RateLimitInfo(60, 0, 0L, "backend", retryAfterSeconds = 9_999L))

                val first = assertNotNull(source.activeCooldownFor(backendEgress, clock.nowMs()))
                assertEquals(1_000L + RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS, first.untilMonotonicMs)
                assertEquals(RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS, first.remainingMs)
                assertTrue(first.wasClamped)
                assertTrue(first.newlyObservedClamp)

                // Subsequent reads must shrink remainingMs against the cached deadline and never re-report clamp.
                clock.advanceMs(10_000L)
                val second = assertNotNull(source.activeCooldownFor(backendEgress, clock.nowMs()))
                assertEquals(1_000L + RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS, second.untilMonotonicMs)
                assertEquals(RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS - 10_000L, second.remainingMs)
                assertFalse(second.newlyObservedClamp)

                // Once expired, the same RateLimitInfo must return null instead of re-arming endlessly.
                clock.advanceMs(RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS - 10_000L)
                assertNull(source.activeCooldownFor(backendEgress, clock.nowMs()))

                // Concurrent state updates and reads across threads must stay free of data races.
                val jobs =
                    (1..8).map { worker ->
                        async(Dispatchers.IO) {
                            repeat(50) { step ->
                                if (worker % 2 == 0) {
                                    rateLimitRepo.updateRateLimit(
                                        RateLimitInfo(60, 0, 0L, "core", retryAfterSeconds = (60 + step).toLong()),
                                    )
                                } else {
                                    source.activeCooldownFor(UpdateEgress(tracker).github(), clock.nowMs())
                                    source.activeCooldownFor(backendEgress, clock.nowMs())
                                }
                            }
                        }
                    }
                jobs.awaitAll()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun a_used_up_github_search_limit_pauses_searches_only() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L, initialWallMs = 1_760_000_000_000L)
            val rateLimitRepo = FakeRateLimitRepository()
            val tracker = CredentialGenerationTracker(FakeTokenStore("gho_token"), FakeHostTokenRepository())
            val source = DefaultEgressCooldownSource(rateLimitRepo, tracker, clock)
            val page = UpdateEgress(tracker).github().copy(source = NetworkSource.Details)
            val search = page.copy(source = NetworkSource.Search)

            rateLimitRepo.info = RateLimitInfo(30, 0, 0L, "search", retryAfterSeconds = 60L)
            assertNotNull(source.activeCooldownFor(search, clock.nowMs()))
            assertNull(source.activeCooldownFor(page, clock.nowMs()))
            assertEquals(0L, source.hostCooldownUntilMs("api.github.com", clock.nowMs()))

            rateLimitRepo.info = RateLimitInfo(5_000, 4_000, 0L, "core")
            assertNotNull(source.activeCooldownFor(search, clock.nowMs()), "other requests must not end the search pause")

            rateLimitRepo.info = RateLimitInfo(5_000, 0, 0L, "core", retryAfterSeconds = 60L)
            assertNotNull(source.activeCooldownFor(page, clock.nowMs()))
            Unit
        }

    @Test
    fun the_first_request_a_used_up_limit_refuses_announces_it_once_unless_it_runs_in_the_background() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L, initialWallMs = 1_760_000_000_000L)
            val rateLimitRepo = RateLimitRepositoryImpl()
            val tracker = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
            val gateway = DefaultNetworkGateway(DefaultEgressCooldownSource(rateLimitRepo, tracker, clock), clock)
            val egress = UpdateEgress(tracker).github()
            val announced = mutableListOf<RateLimitInfo>()
            val collector =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    rateLimitRepo.rateLimitExhaustedEvent.collect { announced += it }
                }
            val lastAllowedAnswer = RateLimitInfo(60, 0, resetTimestamp = 1_760_003_600L)
            rateLimitRepo.updateRateLimit(lastAllowedAnswer, notifyExhausted = false)

            withContext(BackgroundRequest()) { gateway.admit(egress, CONTEXT) }
            gateway.admit(egress, CONTEXT.copy(demand = TaskDemand.SpareCapacityOnly))
            yield()
            assertEquals(emptyList(), announced)

            assertIs<NetworkGateway.LeaseOutcome.Refused>(gateway.withLease(egress, CONTEXT) {})
            gateway.admit(egress, CONTEXT)
            yield()
            assertEquals(listOf(lastAllowedAnswer), announced)
            collector.cancel()
        }

    private companion object {
        val CONTEXT = NetworkAttemptContext(operationId = "op-1", owner = "tests", attemptId = "a1")
    }
}
