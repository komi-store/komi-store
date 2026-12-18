package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.scheduling.DynamicSessionOutcome
import zed.rainxch.core.domain.scheduling.DynamicSourceProfile
import zed.rainxch.core.domain.scheduling.DynamicSourceRegistrationResult
import zed.rainxch.core.domain.scheduling.DynamicStepDirective
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.SourceDisplayPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DynamicSourceHooksTest {
    private fun createGateway(reporter: RecordingDiagnosticReporter): DefaultNetworkGateway {
        val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
        val credentials = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
        return DefaultNetworkGateway(
            cooldownSource = DefaultEgressCooldownSource(FakeRateLimitRepository(), credentials, clock),
            monotonicClock = clock,
            reporter = reporter,
        )
    }

    @Test
    fun test_d_invalid_dynamic_source_profile_rejected_atomically_with_warning() =
        runBlocking {
            val reporter = RecordingDiagnosticReporter()
            val gateway = createGateway(reporter)

            val valid = DynamicSourceProfile(sourceId = "valid-plugin", maxConcurrent = 2)
            assertIs<DynamicSourceRegistrationResult.Registered>(gateway.registerDynamicSource(valid))

            val invalidProfiles =
                listOf(
                    DynamicSourceProfile(sourceId = "bad-cap", maxConcurrent = 99),
                    DynamicSourceProfile(sourceId = "bad id with space", maxConcurrent = 2),
                    DynamicSourceProfile(sourceId = "bad-window", maxConcurrent = 2, requestsPerWindow = 999),
                    DynamicSourceProfile(sourceId = "bad-timeout", maxConcurrent = 2, stepTimeoutMs = 999_999L),
                )

            for (candidate in invalidProfiles) {
                val res = gateway.registerDynamicSource(candidate)
                assertIs<DynamicSourceRegistrationResult.Rejected>(res)
            }

            // Valid source remains unaffected (warm host into Normal state so its declared cap 2 applies).
            val warmEgress =
                NetworkEgress(
                    host = "example.test",
                    credentialGroup = "js:anon",
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    source = NetworkSource.Browse,
                    sourceKey = "js:valid-plugin",
                )
            repeat(ChannelGate.CLEAN_SUCCESSES_FOR_NORMAL) {
                gateway.reportSignal(warmEgress, AdapterSignal.Ok)
            }
            assertEquals(2, gateway.effectiveCapForSource("js:valid-plugin", "example.test"))

            val warnEvents =
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .filter { it.fallbackKind == "DynamicSourceRejected" && it.severity == DiagnosticSeverity.WARN }
            assertEquals(invalidProfiles.size, warnEvents.size)
        }

    @Test
    fun dynamic_source_keys_share_trim_and_lowercase_normalization() {
        val reporter = RecordingDiagnosticReporter()
        val registry = DynamicSourceRegistry()
        val profile = DynamicSourceProfile(sourceId = "Mixed-Case", maxConcurrent = 2)

        val registered = assertIs<DynamicSourceRegistrationResult.Registered>(registry.register(profile, reporter))
        assertEquals("js:mixed-case", registered.sourceKey)
        assertNotNull(registry.profileForSourceKey(" JS:MIXED-CASE "))
        // Lookup stays keyed by the namespaced source key; bare source ids are never remapped.
        assertNull(registry.profileForSourceKey("mixed-case"))
        assertEquals(setOf("js:mixed-case"), registry.registeredSourceKeys())

        assertFalse(registry.unregister("js:missing"))
        assertTrue(registry.unregister(" JS:MIXED-CASE "))
        assertNull(registry.profileForSourceKey("js:mixed-case"))
    }

    @Test
    fun fake_200_html_penalties_accumulate_without_an_intermediate_ok() =
        runBlocking {
            val underlying = createGateway(RecordingDiagnosticReporter())
            val gateway = SignalRecordingGateway(underlying)
            val runner = DynamicSourceSessionRunner(gateway)
            val sourceKey = "js:fake-html"
            val host = "hijack.test"

            repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) { index ->
                val outcome =
                    runner.run(
                        params =
                            DynamicSourceSessionRunner.SessionParams(
                                sourceKey = sourceKey,
                                operationId = "js-fake200-$index",
                            ),
                        initialDirective =
                            DynamicStepDirective.RequestNextHop(
                                host = host,
                                url = "https://$host/page",
                                credentialGroup = "js:anon",
                            ),
                        fetchHttp = { DynamicSourceSessionRunner.HttpStepResponse(200, "<html>login</html>") },
                        parseStep = { _, _ ->
                            DynamicStepDirective.Fail(penalizeChannel = true, detail = "fake200")
                        },
                        awaitUserChallenge = { DynamicStepDirective.Complete(SourceDisplayPayload()) },
                    )
                assertIs<DynamicSessionOutcome.Failed>(outcome)
            }
            assertEquals(ChannelGate.HARD_FAIL_TRIP_THRESHOLD, gateway.signals.size)
            assertTrue(gateway.signals.all { it.second is AdapterSignal.HardFail })
            assertEquals(ChannelGate.HealthState.Suspended, underlying.channelSnapshot(host).state)
            assertEquals(0, underlying.activeCountForSource(sourceKey))
        }

    @Test
    fun non_penalizing_parse_failure_reports_ok_once() =
        runBlocking {
            val underlying = createGateway(RecordingDiagnosticReporter())
            val gateway = SignalRecordingGateway(underlying)
            val runner = DynamicSourceSessionRunner(gateway)
            val outcome =
                runner.run(
                    params =
                        DynamicSourceSessionRunner.SessionParams(
                            sourceKey = "js:soft-fail",
                            operationId = "js-soft-fail",
                        ),
                    initialDirective =
                        DynamicStepDirective.RequestNextHop(
                            host = "soft-fail.test",
                            url = "https://soft-fail.test/page",
                            credentialGroup = "js:anon",
                        ),
                    fetchHttp = { DynamicSourceSessionRunner.HttpStepResponse(200, "<html>empty</html>") },
                    parseStep = { _, _ ->
                        DynamicStepDirective.Fail(penalizeChannel = false, detail = "emptyPage")
                    },
                    awaitUserChallenge = { DynamicStepDirective.Complete(SourceDisplayPayload()) },
                )
            assertIs<DynamicSessionOutcome.Failed>(outcome)
            assertEquals(1, gateway.signals.size)
            assertEquals(AdapterSignal.Ok, gateway.signals.single().second)
            assertEquals(0, underlying.activeCountForSource("js:soft-fail"))
        }

    private class SignalRecordingGateway(
        private val delegate: NetworkGateway,
    ) : NetworkGateway by delegate {
        val signals = mutableListOf<Pair<NetworkEgress, AdapterSignal>>()

        override suspend fun reportSignal(
            egress: NetworkEgress,
            signal: AdapterSignal,
            context: NetworkAttemptContext?,
        ) {
            signals += egress to signal
            delegate.reportSignal(egress, signal, context)
        }
    }

    @Test
    fun test_d_multi_step_session_releases_http_slot_before_sandbox_and_holds_zero_slots_on_challenge() =
        runBlocking {
            val gateway = createGateway(RecordingDiagnosticReporter())
            val profile = DynamicSourceProfile(sourceId = "demo-source", maxConcurrent = 2)
            assertIs<DynamicSourceRegistrationResult.Registered>(gateway.registerDynamicSource(profile))

            val runner = DynamicSourceSessionRunner(gateway)
            val sourceKey = profile.sourceKey
            val observedInFetch = mutableListOf<Int>()
            val observedInParse = mutableListOf<Int>()
            val challengeStarted = CompletableDeferred<SourceDisplayPayload?>()
            val challengeResume = CompletableDeferred<Unit>()
            var activeDuringChallenge = -1

            val job =
                async {
                    runner.run(
                        params = DynamicSourceSessionRunner.SessionParams(sourceKey, "js-session-1"),
                        initialDirective =
                            DynamicStepDirective.RequestNextHop("plugin-host.test", "https://plugin-host.test/step1"),
                        fetchHttp = { hop ->
                            observedInFetch += gateway.activeCountForSource(sourceKey)
                            DynamicSourceSessionRunner.HttpStepResponse(200, "body:${hop.url}")
                        },
                        parseStep = { hop, _ ->
                            observedInParse += gateway.activeCountForSource(sourceKey)
                            if (hop.url.endsWith("step1")) buildDirtyChallengeDirective() else buildFinalCompleteDirective()
                        },
                        awaitUserChallenge = { challenge ->
                            activeDuringChallenge = gateway.activeCountForSource(sourceKey)
                            challengeStarted.complete(challenge.display)
                            challengeResume.await()
                            DynamicStepDirective.RequestNextHop("plugin-host.test", "https://plugin-host.test/step2")
                        },
                    )
                }

            val challengeDisplay = challengeStarted.await()
            assertEquals(0, activeDuringChallenge, "Suspended user challenge must hold 0 gateway slots")
            assertEquals(0, gateway.activeCountForSource(sourceKey))
            assertSanitizedChallengePayload(challengeDisplay)

            challengeResume.complete(Unit)
            val outcome = assertIs<DynamicSessionOutcome.Completed>(job.await())
            assertEquals(listOf(1, 1), observedInFetch)
            assertEquals(listOf(0, 0), observedInParse)
            assertEquals(0, gateway.activeCountForSource(sourceKey))
            assertFalse(outcome.display.extractedText!!.contains('\u202E'))
            assertEquals("Done[31m", outcome.display.title)
            assertEquals("abcdef", outcome.display.attributes.toMap()["sha"])
        }

    private fun buildDirtyChallengeDirective(): DynamicStepDirective =
        DynamicStepDirective.SuspendForUserChallenge(
            challengeId = "ch-1",
            display =
                SourceDisplayPayload(
                    title = "Challenge\u0000\u202E Title " + "x".repeat(600),
                    extractedText = "Token\u0007\u2066 " + "a".repeat(9_000),
                    attributes = (1..80).map { i -> "k\u0000$i" to "v\u202E$i" },
                ),
        )

    private fun buildFinalCompleteDirective(): DynamicStepDirective =
        DynamicStepDirective.Complete(
            display =
                SourceDisplayPayload(
                    title = "Done\u001B[31m",
                    extractedText = "Payload\u202EOK",
                    attributes = listOf("sha\u0000" to "abc\u0008def"),
                ),
        )

    private fun assertSanitizedChallengePayload(display: SourceDisplayPayload?) {
        assertTrue(display != null)
        assertFalse(display.title!!.contains('\u0000'))
        assertFalse(display.title!!.contains('\u202E'))
        assertTrue(display.title!!.length <= SourceDisplayPayload.MAX_TITLE_LENGTH)
        assertTrue(display.extractedText!!.length <= SourceDisplayPayload.MAX_TEXT_LENGTH)
        assertTrue(display.attributes.size <= SourceDisplayPayload.MAX_ATTRIBUTES)
    }

    @Test
    fun test_d_mid_session_cancellation_tears_down_cleanly_without_leaking_slots() =
        runBlocking {
            val reporter = RecordingDiagnosticReporter()
            val gateway = createGateway(reporter)
            val profile = DynamicSourceProfile(sourceId = "cancel-source", maxConcurrent = 2)
            assertIs<DynamicSourceRegistrationResult.Registered>(gateway.registerDynamicSource(profile))

            val runner = DynamicSourceSessionRunner(gateway)
            val enteredFetch = CompletableDeferred<Unit>()

            val running =
                async {
                    runner.run(
                        params =
                            DynamicSourceSessionRunner.SessionParams(
                                sourceKey = profile.sourceKey,
                                operationId = "js-cancel-1",
                            ),
                        initialDirective =
                            DynamicStepDirective.RequestNextHop(
                                host = "cancel-host.test",
                                url = "https://cancel-host.test/hang",
                            ),
                        fetchHttp = {
                            enteredFetch.complete(Unit)
                            delay(60_000L)
                            DynamicSourceSessionRunner.HttpStepResponse(200, "never")
                        },
                        parseStep = { _, _ -> DynamicStepDirective.Complete(SourceDisplayPayload()) },
                        awaitUserChallenge = { DynamicStepDirective.Complete(SourceDisplayPayload()) },
                    )
                }

            enteredFetch.await()
            assertEquals(1, gateway.activeCountForSource(profile.sourceKey))
            running.cancel()

            var caughtCancel = false
            try {
                running.await()
            } catch (_: CancellationException) {
                caughtCancel = true
            }
            assertTrue(caughtCancel)
            assertEquals(0, gateway.activeCountForSource(profile.sourceKey))
        }

    @Test
    fun test_d_step_timeout_bounds_hanging_fetch_and_releases_gateway_slot() {
        runBlocking {
            val gateway = createGateway(RecordingDiagnosticReporter())
            val profile =
                DynamicSourceProfile(
                    sourceId = "timeout-source",
                    maxConcurrent = 2,
                    stepTimeoutMs = DynamicSourceProfile.MIN_STEP_TIMEOUT_MS,
                )
            assertIs<DynamicSourceRegistrationResult.Registered>(gateway.registerDynamicSource(profile))

            val runner = DynamicSourceSessionRunner(gateway)
            val outcome =
                runner.run(
                    params = DynamicSourceSessionRunner.SessionParams(profile.sourceKey, "js-timeout"),
                    initialDirective =
                        DynamicStepDirective.RequestNextHop(
                            host = "slow-host.test",
                            url = "https://slow-host.test/hang",
                        ),
                    fetchHttp = {
                        delay(10_000L)
                        DynamicSourceSessionRunner.HttpStepResponse(200, "never")
                    },
                    parseStep = { _, _ -> DynamicStepDirective.Complete(SourceDisplayPayload()) },
                    awaitUserChallenge = { DynamicStepDirective.Complete(SourceDisplayPayload()) },
                )

            val failed = assertIs<DynamicSessionOutcome.Failed>(outcome)
            assertEquals(FailureCode.NetworkUnreachable, failed.code)
            assertEquals("DynamicStepTimeoutException", failed.detail)
            assertEquals(0, gateway.activeCountForSource(profile.sourceKey))
        }
    }
}
