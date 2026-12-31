package zed.rainxch.core.data.scheduling

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.BackendException
import zed.rainxch.core.data.network.ForgejoApiClient
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.data.network.RateLimitedException
import zed.rainxch.core.data.network.createPlatformHttpClient
import zed.rainxch.core.data.repository.GithubWindowResponse
import zed.rainxch.core.data.repository.NoopLogger
import zed.rainxch.core.data.repository.OFFLINE_PROXY
import zed.rainxch.core.data.repository.testApp
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LargeClass")
class GatewayWindowFetcherTest {
    @Test
    fun hop_lease_is_released_before_reporting_signal_and_before_next_hop_admission(): Unit =
        runBlocking {
            val gateway = RecordingGateway()
            val selectedHosts = mutableListOf<String>()
            val fetcher =
                fetcher(
                    gateway = gateway,
                    backendFetch = { Result.failure(BackendException(503)) },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            assertEquals(
                listOf(
                    UpdateHop(UpdateHopKind.Backend, UpdateEgress.BACKEND_HOST),
                    UpdateHop(UpdateHopKind.GitHub, UpdateEgress.GITHUB_HOST),
                ),
                fetcher.routeFor(testApp()),
            )

            val result = fetcher.fetchWindow(testApp(), CONTEXT, onHostSelected = { selectedHosts += it })

            assertTrue(assertIs<WindowFetchResult.Releases>(result).releases.isEmpty())
            assertEquals(listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST), gateway.admissions.map { it.host })
            assertEquals(listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST), selectedHosts)
            assertEquals(listOf(0, 0), gateway.activeAtAdmission)
            assertEquals(listOf(0, 0), gateway.activeAtSignal)
            assertEquals(0, gateway.active)
            assertEquals(2, gateway.releaseCount)
            assertEquals(2, gateway.signals.size)
            assertIs<AdapterSignal.HardFail>(gateway.signals[0].second)
            assertIs<AdapterSignal.Ok>(gateway.signals[1].second)
        }

    @Test
    fun refused_hop_returns_verdict_immediately_without_holding_lease_or_calling_upstream() =
        runBlocking {
            val gateway =
                RecordingGateway().apply {
                    nextAdmission = NetworkGateway.Admission.WaitSignal(bucketId = "host:backend", reason = "busy")
                }
            var backendCalled = false
            val selectedHosts = mutableListOf<String>()
            val fetcher =
                fetcher(
                    gateway = gateway,
                    backendFetch = {
                        backendCalled = true
                        Result.success(emptyList())
                    },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val result = fetcher.fetchWindow(testApp(), CONTEXT, onHostSelected = { selectedHosts += it })

            // A WaitSignal refused by withLease is no longer a caller-visible verdict: the route ends
            // with TerminalFailure(ResourceStuck) and the refused hop never runs upstream or holds a lease.
            val failed = assertIs<WindowFetchResult.TerminalFailure>(result)
            assertEquals(FailureCode.ResourceStuck, failed.failure.code)
            assertEquals("busy", failed.failure.detail)
            assertEquals(listOf(UpdateEgress.BACKEND_HOST), gateway.admissions.map { it.host })
            assertEquals(0, gateway.active)
            assertEquals(0, gateway.releaseCount)
            assertTrue(!backendCalled)
            assertTrue(selectedHosts.isEmpty())
            assertTrue(gateway.signals.isEmpty())
        }

    @Test
    fun refused_defer_until_admission_maps_to_cooldown_terminal_failure() =
        runBlocking {
            val gateway =
                RecordingGateway().apply {
                    nextAdmission =
                        NetworkGateway.Admission.DeferUntil(monotonicAtMs = 5_000L, reason = "cooldown")
                }
            var backendCalled = false
            val fetcher =
                fetcher(
                    gateway = gateway,
                    backendFetch = {
                        backendCalled = true
                        Result.success(emptyList())
                    },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val result = fetcher.fetchWindow(testApp(), CONTEXT)

            // DeferUntil is absorbed by withLease: a refused deferred admission becomes CooldownActive.
            val failed = assertIs<WindowFetchResult.TerminalFailure>(result)
            assertEquals(FailureCode.CooldownActive, failed.failure.code)
            assertEquals("cooldown", failed.failure.detail)
            assertEquals(listOf(UpdateEgress.BACKEND_HOST), gateway.admissions.map { it.host })
            assertEquals(0, gateway.active)
            assertEquals(0, gateway.releaseCount)
            assertTrue(!backendCalled)
            assertTrue(gateway.signals.isEmpty())
        }

    @Test
    fun backend_404_three_way_classification_distinguishes_signed_in_vs_anonymous_and_authoritative_404() =
        runBlocking {
            val authedGateway = RecordingGateway()
            val authedFetcher =
                fetcher(
                    gateway = authedGateway,
                    tokenStore = FakeTokenStore(initialToken = "gho_authed"),
                    backendFetch = { Result.failure(BackendException(404)) },
                    githubFetch = { GithubWindowResponse.NotFound },
                )

            // Signed-in Backend 404 -> SoftGlitch("hopMissFallbackable") -> GitHub fallback; the
            // authoritative GitHub 404 then terminates the run with TargetNotFound.
            val signedInResult = authedFetcher.fetchWindow(testApp(), CONTEXT)

            val signedInFailure = assertIs<WindowFetchResult.TerminalFailure>(signedInResult)
            assertEquals(FailureCode.TargetNotFound, signedInFailure.failure.code)
            assertEquals(
                listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST),
                authedGateway.admissions.map { it.host },
            )
            assertEquals(2, authedGateway.signals.size)
            val backendSignal = assertIs<AdapterSignal.SoftGlitch>(authedGateway.signals[0].second)
            assertEquals("hopMissFallbackable", backendSignal.reason)
            val ghSignal = assertIs<AdapterSignal.TargetTerminal>(authedGateway.signals[1].second)
            assertEquals(AdapterSignal.TerminalKind.TargetNotFound, ghSignal.kind)
            assertEquals(0, authedGateway.active)

            // Anonymous Backend 404 -> TargetTerminal(TargetNotFound), terminating before GitHub.
            val anonGateway = RecordingGateway()
            val anonFetcher =
                fetcher(
                    gateway = anonGateway,
                    tokenStore = FakeTokenStore(initialToken = null),
                    backendFetch = { Result.failure(BackendException(404)) },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val anonResult = anonFetcher.fetchWindow(testApp(), CONTEXT)

            val anonFailure = assertIs<WindowFetchResult.TerminalFailure>(anonResult)
            assertEquals(FailureCode.TargetNotFound, anonFailure.failure.code)
            assertEquals(listOf(UpdateEgress.BACKEND_HOST), anonGateway.admissions.map { it.host })
            val anonSignal = assertIs<AdapterSignal.TargetTerminal>(anonGateway.signals.single().second)
            assertEquals(AdapterSignal.TerminalKind.TargetNotFound, anonSignal.kind)
            assertEquals(0, anonGateway.active)
        }

    @Test
    fun github_fake_200_html_hijack_reports_hard_fail() =
        runBlocking {
            val gateway =
                RecordingGateway().apply {
                    // A refused backend admission advances the route to GitHub without a backend signal.
                    nextAdmission = NetworkGateway.Admission.SwitchHop(FailureCode.NetworkUnreachable)
                }
            val selectedHosts = mutableListOf<String>()
            val htmlClient =
                HttpClient(
                    MockEngine {
                        respond(
                            content = "<!DOCTYPE html><html><body>Captive Portal Login</body></html>",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString()),
                        )
                    },
                ) {
                    expectSuccess = false
                }
            try {
                val fetcher = fetcher(gateway = gateway, githubClient = htmlClient)
                val result = fetcher.fetchWindow(testApp(), CONTEXT, onHostSelected = { selectedHosts += it })

                val failed = assertIs<WindowFetchResult.TerminalFailure>(result)
                assertEquals(FailureCode.NetworkUnreachable, failed.failure.code)
                assertEquals("fake200HtmlHijack", failed.failure.detail)
                assertEquals(
                    listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST),
                    gateway.admissions.map { it.host },
                )
                assertEquals(listOf(UpdateEgress.GITHUB_HOST), selectedHosts)
                assertEquals(0, gateway.active)
                assertEquals(1, gateway.releaseCount)
                val signal = assertIs<AdapterSignal.HardFail>(gateway.signals.single().second)
                assertEquals("fake200HtmlHijack", signal.reason)
                assertTrue(!signal.isConnectivityError)
            } finally {
                htmlClient.close()
            }
        }

    @Test
    fun backend_429_reports_rate_limited_and_switches_to_github_while_401_terminates_auth_required() =
        runBlocking {
            val rateLimitGateway = RecordingGateway()
            val rateLimitedFetcher =
                fetcher(
                    gateway = rateLimitGateway,
                    backendFetch = {
                        Result.failure(
                            RateLimitedException(
                                retryAfterSeconds = 120L,
                                httpDateHeader = "Wed, 21 Oct 2015 07:28:00 GMT",
                            ),
                        )
                    },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val rateLimitedResult = rateLimitedFetcher.fetchWindow(testApp(), CONTEXT)

            assertTrue(assertIs<WindowFetchResult.Releases>(rateLimitedResult).releases.isEmpty())
            assertEquals(
                listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST),
                rateLimitGateway.admissions.map { it.host },
            )
            assertEquals(2, rateLimitGateway.signals.size)
            val rateSignal = assertIs<AdapterSignal.RateLimited>(rateLimitGateway.signals[0].second)
            assertEquals(120L, rateSignal.retryAfterSeconds)
            assertEquals("Wed, 21 Oct 2015 07:28:00 GMT", rateSignal.httpDateHeader)
            assertIs<AdapterSignal.Ok>(rateLimitGateway.signals[1].second)
            assertEquals(0, rateLimitGateway.active)

            val authGateway =
                RecordingGateway().apply {
                    nextAdmission = NetworkGateway.Admission.SwitchHop(FailureCode.NetworkUnreachable)
                }
            val unauthorizedFetcher =
                fetcher(
                    gateway = authGateway,
                    githubFetch = { GithubWindowResponse.Unauthorized },
                )

            val unauthorizedResult = unauthorizedFetcher.fetchWindow(testApp(), CONTEXT)

            val unauthorizedFailure = assertIs<WindowFetchResult.TerminalFailure>(unauthorizedResult)
            assertEquals(FailureCode.AuthRequired, unauthorizedFailure.failure.code)
            assertEquals(
                listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST),
                authGateway.admissions.map { it.host },
            )
            assertEquals(
                AdapterSignal.TerminalKind.Unauthorized,
                assertIs<AdapterSignal.TargetTerminal>(authGateway.signals.single().second).kind,
            )
            assertEquals(0, authGateway.active)
        }

    @Test
    fun recorded_forgejo_host_uses_credential_generation_group_and_single_hop_route() =
        runBlocking {
            val gateway = RecordingGateway()
            val hostTokens = FakeHostTokenRepository()
            hostTokens.set("codeberg.org", "cb_tok")
            val tracker = CredentialGenerationTracker(FakeTokenStore(), hostTokens)
            tracker.applyForgejoTokens(listOf(hostTokens.get("codeberg.org")!!))
            val fetcher =
                fetcher(
                    gateway = gateway,
                    tracker = tracker,
                    forgejoFetch = { _, _ -> Result.failure(Exception("HTTP 404: Not Found")) },
                )

            val app = testApp().copy(sourceHost = "codeberg.org")
            assertEquals(
                listOf(UpdateHop(UpdateHopKind.Forgejo, "codeberg.org")),
                fetcher.routeFor(app),
            )
            val result = fetcher.fetchWindow(app, CONTEXT)

            assertEquals(
                FailureCode.TargetNotFound,
                assertIs<WindowFetchResult.TerminalFailure>(result).failure.code,
            )
            assertEquals("codeberg.org", gateway.admissions.single().host)
            assertEquals("forgejo:codeberg.org:auth#1", gateway.admissions.single().credentialGroup)
            assertEquals(
                AdapterSignal.TerminalKind.TargetNotFound,
                assertIs<AdapterSignal.TargetTerminal>(gateway.signals.single().second).kind,
            )
            assertEquals(0, gateway.active)
        }

    @Test
    fun forgejo_429_uses_retry_after_for_cooldown_and_signal() =
        runBlocking {
            val gateway = RecordingGateway()
            val fetcher =
                fetcher(
                    gateway = gateway,
                    forgejoFetch = { _, _ ->
                        Result.failure(
                            RateLimitException(
                                RateLimitInfo(
                                    limit = 60,
                                    remaining = 0,
                                    resetTimestamp = 0L,
                                    resource = "forgejo",
                                    retryAfterSeconds = 120L,
                                    retryAfterHeader = "120",
                                ),
                            ),
                        )
                    },
                )
            val result = fetcher.fetchWindow(testApp().copy(sourceHost = "codeberg.org"), CONTEXT)
            val failure = assertIs<WindowFetchResult.TerminalFailure>(result)
            assertEquals(FailureCode.CooldownActive, failure.failure.code)
            assertEquals(121_000L, failure.failure.retryAfterMs)
            val signal = assertIs<AdapterSignal.RateLimited>(gateway.signals.single().second)
            assertEquals(120L, signal.retryAfterSeconds)
        }

    @Test
    fun a_broken_forgejo_server_is_asked_once_and_gives_up_before_the_whole_check_does() =
        runBlocking {
            val requests = CopyOnWriteArrayList<HttpRequestData>()
            val baseClient =
                HttpClient(
                    MockEngine { request ->
                        requests += request
                        respond("upstream down", HttpStatusCode.BadGateway)
                    },
                )
            val registry =
                ForgejoClientRegistry(
                    proxyConfigFlow = MutableStateFlow(OFFLINE_PROXY),
                    hostTokenRepository = FakeHostTokenRepository(),
                    clientFactory = { host, _ -> ForgejoApiClient.createForTesting(host, baseClient, FakeHostTokenRepository()) },
                )
            val fetcher =
                GatewayWindowFetcher(
                    backendApiClient = BackendApiClient(MutableStateFlow(OFFLINE_PROXY), FakeTokenStore()),
                    githubClient = { baseClient },
                    forgejoClientRegistry = registry,
                    gateway = RecordingGateway(),
                    updateEgress = UpdateEgress(CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())),
                    logger = NoopLogger,
                )
            try {
                val result = fetcher.fetchWindow(testApp().copy(sourceHost = "codeberg.org"), CONTEXT)

                assertFalse(result is WindowFetchResult.Releases)
                val timeoutMs = requests.single().getCapabilityOrNull(HttpTimeoutCapability)?.requestTimeoutMillis
                assertTrue(timeoutMs != null && timeoutMs < UpdateTasksImpl.DEFAULT_ZERO_PROGRESS_TIMEOUT_MS)
            } finally {
                registry.close()
                baseClient.close()
            }
        }

    @Test
    fun forgejo_http_429_cools_only_the_forgejo_adapter_and_keeps_the_github_rate_limit_empty() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val githubRateLimit = FakeRateLimitRepository()
            val tracker = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
            val gateway =
                DefaultNetworkGateway(
                    cooldownSource = DefaultEgressCooldownSource(githubRateLimit, tracker, clock),
                    monotonicClock = clock,
                    reporter = RecordingDiagnosticReporter(),
                    initialConfig = NetworkGatewayConfig(),
                )
            var forgejoCalls = 0
            val fetcher =
                fetcher(
                    gateway = gateway,
                    forgejoFetch = { _, _ ->
                        forgejoCalls += 1
                        Result.failure(
                            HttpStatusException(
                                statusCode = 429,
                                description = "Too Many Requests",
                                retryAfterHeader = "120",
                                retryAfterSeconds = 120L,
                                httpDateHeader = "Wed, 21 Oct 2015 07:27:00 GMT",
                            ),
                        )
                    },
                )

            val result = fetcher.fetchWindow(testApp().copy(sourceHost = "codeberg.org"), CONTEXT)
            val failure = assertIs<WindowFetchResult.TerminalFailure>(result)
            assertEquals(FailureCode.CooldownActive, failure.failure.code)
            assertEquals(121_000L, failure.failure.retryAfterMs)
            assertEquals(1, forgejoCalls)
            assertNull(
                githubRateLimit.getCurrentRateLimit(),
                "a Forgejo 429 must not write the global GitHub RateLimitRepository",
            )
            assertEquals(0, gateway.effectiveCapForSource("codeberg.org", "codeberg.org"))
            assertTrue(gateway.effectiveCapForSource("api.github.com", "api.github.com") > 0)
        }

    @Test
    fun backend_http_status_exception_uses_the_same_status_classification_as_backend_exception() =
        runBlocking {
            val signedInGateway = RecordingGateway()
            val signedInFetcher =
                fetcher(
                    gateway = signedInGateway,
                    tokenStore = FakeTokenStore(initialToken = "gho_authed"),
                    backendFetch = { Result.failure(HttpStatusException(404, "Not Found")) },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val signedInResult = signedInFetcher.fetchWindow(testApp(), CONTEXT)

            assertTrue(assertIs<WindowFetchResult.Releases>(signedInResult).releases.isEmpty())
            assertEquals(
                listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST),
                signedInGateway.admissions.map { it.host },
            )
            assertEquals(2, signedInGateway.signals.size)
            val backendSignal = assertIs<AdapterSignal.SoftGlitch>(signedInGateway.signals[0].second)
            assertEquals("hopMissFallbackable", backendSignal.reason)
            assertIs<AdapterSignal.Ok>(signedInGateway.signals[1].second)
            assertEquals(0, signedInGateway.active)

            val unauthorizedGateway = RecordingGateway()
            val unauthorizedFetcher =
                fetcher(
                    gateway = unauthorizedGateway,
                    backendFetch = { Result.failure(HttpStatusException(401, "Unauthorized")) },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val unauthorizedResult = unauthorizedFetcher.fetchWindow(testApp(), CONTEXT)

            val unauthorizedFailure = assertIs<WindowFetchResult.TerminalFailure>(unauthorizedResult)
            assertEquals(FailureCode.AuthRequired, unauthorizedFailure.failure.code)
            assertEquals(listOf(UpdateEgress.BACKEND_HOST), unauthorizedGateway.admissions.map { it.host })
            val unauthorizedSignal = assertIs<AdapterSignal.TargetTerminal>(unauthorizedGateway.signals.single().second)
            assertEquals(AdapterSignal.TerminalKind.Unauthorized, unauthorizedSignal.kind)
            assertEquals(0, unauthorizedGateway.active)
        }

    @Test
    fun forgejo_failure_accepts_http_status_exception_in_addition_to_legacy_http_prefix_message() =
        runBlocking {
            val gateway = RecordingGateway()
            val fetcher =
                fetcher(
                    gateway = gateway,
                    forgejoFetch = { _, _ -> Result.failure(HttpStatusException(404, "Not Found")) },
                )

            val result = fetcher.fetchWindow(testApp().copy(sourceHost = "codeberg.org"), CONTEXT)

            assertEquals(
                FailureCode.TargetNotFound,
                assertIs<WindowFetchResult.TerminalFailure>(result).failure.code,
            )
            assertEquals("codeberg.org", gateway.admissions.single().host)
            assertEquals(
                AdapterSignal.TerminalKind.TargetNotFound,
                assertIs<AdapterSignal.TargetTerminal>(gateway.signals.single().second).kind,
            )
            assertEquals(0, gateway.active)
        }

    @Test
    fun hop_switch_reports_retrying_hop_wait_and_grants_once_per_executed_hop() =
        runBlocking {
            val gateway = RecordingGateway()
            val events = mutableListOf<String>()
            val fetcher =
                fetcher(
                    gateway = gateway,
                    backendFetch = { Result.failure(BackendException(503)) },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val result =
                fetcher.fetchWindowWithCallbacks(
                    app = testApp(),
                    context = CONTEXT,
                    onHostSelected = { events += "host:$it" },
                    onWait = { events += "wait:${it.wireName}" },
                    onGranted = { events += "granted" },
                )

            assertTrue(assertIs<WindowFetchResult.Releases>(result).releases.isEmpty())
            assertEquals(
                listOf(
                    "granted",
                    "host:${UpdateEgress.BACKEND_HOST}",
                    "wait:${TaskWaitReason.RetryingHop.wireName}",
                    "granted",
                    "host:${UpdateEgress.GITHUB_HOST}",
                ),
                events,
            )
            assertEquals(
                listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST),
                gateway.admissions.map { it.host },
            )
            assertEquals(2, gateway.releaseCount)
            assertEquals(0, gateway.active)
        }

    @Test
    fun smart_overflow_primary_grant_reuses_the_admitted_lease_without_re_admission_or_double_release() =
        runBlocking {
            val gateway = RecordingGateway()
            var backendCalls = 0
            val selectedHosts = mutableListOf<String>()
            val grants = mutableListOf<Unit>()
            val waits = mutableListOf<TaskWaitReason>()
            val fetcher =
                fetcher(
                    gateway = gateway,
                    tokenStore = FakeTokenStore("overflow-token"),
                    smartOverflowEnabled = true,
                    backendFetch = {
                        backendCalls += 1
                        Result.success(emptyList())
                    },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val result =
                fetcher.fetchWindowWithCallbacks(
                    app = testApp(),
                    context = CONTEXT,
                    onHostSelected = { selectedHosts += it },
                    onWait = { waits += it },
                    onGranted = { grants += Unit },
                )

            assertTrue(assertIs<WindowFetchResult.Releases>(result).releases.isEmpty())
            assertEquals(listOf(UpdateEgress.BACKEND_HOST), gateway.admissions.map { it.host })
            assertEquals(listOf(0), gateway.activeAtAdmission)
            assertEquals(listOf(UpdateEgress.BACKEND_HOST), selectedHosts)
            assertEquals(1, backendCalls)
            assertEquals(1, grants.size)
            assertTrue(waits.isEmpty())
            assertEquals(1, gateway.releaseCount)
            assertEquals(0, gateway.active)
            val signal = assertIs<AdapterSignal.Ok>(gateway.signals.single().second)
            assertEquals(AdapterSignal.Ok, signal)
        }

    @Test
    fun queued_request_rechecks_before_network_and_returns_check_disabled_without_sending() =
        runBlocking {
            val gateway =
                RecordingGateway().apply {
                    waitReasonOnLease = TaskWaitReason.WaitingSlot
                }
            var backendCalls = 0
            var rechecks = 0
            val waits = mutableListOf<TaskWaitReason>()
            val selectedHosts = mutableListOf<String>()
            val fetcher =
                fetcher(
                    gateway = gateway,
                    backendFetch = {
                        backendCalls += 1
                        Result.success(emptyList())
                    },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val result =
                fetcher.fetchWindowWithCallbacks(
                    app = testApp(),
                    context = CONTEXT,
                    onHostSelected = { selectedHosts += it },
                    onWait = { waits += it },
                    beforeNetwork = {
                        rechecks += 1
                        false
                    },
                )

            assertEquals(WindowFetchResult.CheckDisabled, result)
            assertEquals(listOf(TaskWaitReason.WaitingSlot), waits)
            assertEquals(1, rechecks)
            assertEquals(0, backendCalls)
            assertTrue(selectedHosts.isEmpty())
            assertEquals(listOf(UpdateEgress.BACKEND_HOST), gateway.admissions.map { it.host })
            assertEquals(1, gateway.releaseCount)
            assertEquals(0, gateway.active)
            assertTrue(gateway.signals.isEmpty(), "a check-disabled hop must not report a network signal")
        }

    @Test
    fun smart_overflow_primary_grant_switch_hop_does_not_re_admit_backend(): Unit =
        runBlocking {
            val gateway = RecordingGateway()
            val waits = mutableListOf<TaskWaitReason>()
            val grants = mutableListOf<Unit>()
            val selectedHosts = mutableListOf<String>()
            val fetcher =
                fetcher(
                    gateway = gateway,
                    smartOverflowEnabled = true,
                    backendFetch = { Result.failure(BackendException(503)) },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val result =
                fetcher.fetchWindowWithCallbacks(
                    app = testApp(),
                    context = CONTEXT,
                    onHostSelected = { selectedHosts += it },
                    onWait = { waits += it },
                    onGranted = { grants += Unit },
                )

            assertTrue(assertIs<WindowFetchResult.Releases>(result).releases.isEmpty())
            assertEquals(
                listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST),
                gateway.admissions.map { it.host },
            )
            assertEquals(listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST), selectedHosts)
            assertEquals(listOf(TaskWaitReason.RetryingHop), waits)
            assertEquals(2, grants.size)
            assertEquals(2, gateway.releaseCount)
            assertEquals(0, gateway.active)
            val backendSignal = assertIs<AdapterSignal.HardFail>(gateway.signals[0].second)
            assertEquals("http503", backendSignal.reason)
            assertIs<AdapterSignal.Ok>(gateway.signals[1].second)
        }

    @Test
    fun queued_request_runs_network_after_one_recheck_when_still_enabled(): Unit =
        runBlocking {
            val gateway =
                RecordingGateway().apply {
                    waitReasonOnLease = TaskWaitReason.WaitingSlot
                }
            var backendCalls = 0
            var rechecks = 0
            val selectedHosts = mutableListOf<String>()
            val fetcher =
                fetcher(
                    gateway = gateway,
                    backendFetch = {
                        backendCalls += 1
                        Result.success(emptyList())
                    },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val result =
                fetcher.fetchWindowWithCallbacks(
                    app = testApp(),
                    context = CONTEXT,
                    onHostSelected = { selectedHosts += it },
                    beforeNetwork = {
                        rechecks += 1
                        true
                    },
                )

            assertTrue(assertIs<WindowFetchResult.Releases>(result).releases.isEmpty())
            assertEquals(1, rechecks)
            assertEquals(1, backendCalls)
            assertEquals(listOf(UpdateEgress.BACKEND_HOST), selectedHosts)
            assertEquals(1, gateway.releaseCount)
            assertEquals(0, gateway.active)
            assertIs<AdapterSignal.Ok>(gateway.signals.single().second)
        }

    @Test
    fun unqueued_request_does_not_call_the_before_network_recheck() =
        runBlocking {
            val gateway = RecordingGateway()
            var rechecks = 0
            var backendCalls = 0
            val fetcher =
                fetcher(
                    gateway = gateway,
                    backendFetch = {
                        backendCalls += 1
                        Result.success(emptyList())
                    },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val result =
                fetcher.fetchWindowWithCallbacks(
                    app = testApp(),
                    context = CONTEXT,
                    beforeNetwork = {
                        rechecks += 1
                        false
                    },
                )

            assertTrue(assertIs<WindowFetchResult.Releases>(result).releases.isEmpty())
            assertEquals(0, rechecks)
            assertEquals(1, backendCalls)
            assertEquals(1, gateway.releaseCount)
            assertEquals(0, gateway.active)
        }

    @Test
    fun smart_overflow_routes_to_healthy_idle_hop_and_updates_selected_host() {
        runBlocking {
            val gateway =
                RecordingGateway().apply {
                    nextAdmission = NetworkGateway.Admission.WaitSignal(bucketId = "host:backend", reason = "busy")
                }
            val selectedHosts = mutableListOf<String>()
            var backendCalled = false
            val fetcher =
                fetcher(
                    gateway = gateway,
                    tokenStore = FakeTokenStore("overflow-token"),
                    smartOverflowEnabled = true,
                    backendFetch = {
                        backendCalled = true
                        Result.success(emptyList())
                    },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val result = fetcher.fetchWindow(testApp(), CONTEXT, onHostSelected = { selectedHosts += it })

            assertTrue(assertIs<WindowFetchResult.Releases>(result).releases.isEmpty())
            assertEquals(
                listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST),
                gateway.admissions.map { it.host },
            )
            assertEquals(listOf(UpdateEgress.GITHUB_HOST), selectedHosts)
            assertEquals(0, gateway.active)
            assertEquals(1, gateway.releaseCount)
            assertIs<AdapterSignal.Ok>(gateway.signals.single().second)
            assertTrue(!backendCalled)
        }
    }

    @Test
    fun smart_overflow_failure_falls_back_to_primary_lease_and_restores_primary_host() {
        runBlocking {
            val gateway =
                RecordingGateway().apply {
                    nextAdmission = NetworkGateway.Admission.WaitSignal(bucketId = "host:backend", reason = "busy")
                }
            val selectedHosts = mutableListOf<String>()
            val fetcher =
                fetcher(
                    gateway = gateway,
                    tokenStore = FakeTokenStore("overflow-token"),
                    smartOverflowEnabled = true,
                    backendFetch = { Result.success(emptyList()) },
                    githubFetch = { GithubWindowResponse.ServerError(503) },
                )

            val result = fetcher.fetchWindow(testApp(), CONTEXT, onHostSelected = { selectedHosts += it })

            assertTrue(assertIs<WindowFetchResult.Releases>(result).releases.isEmpty())
            assertEquals(
                listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST, UpdateEgress.BACKEND_HOST),
                gateway.admissions.map { it.host },
            )
            // Overflow selects GitHub; after its failure the fetcher restores the primary host before
            // queueing the primary lease, and granting that lease selects the primary host again.
            assertEquals(
                listOf(UpdateEgress.GITHUB_HOST, UpdateEgress.BACKEND_HOST, UpdateEgress.BACKEND_HOST),
                selectedHosts,
            )
            assertEquals(listOf(0, 0, 0), gateway.activeAtAdmission)
            assertEquals(listOf(0, 0), gateway.activeAtSignal)
            assertEquals(0, gateway.active)
            assertEquals(2, gateway.releaseCount)
            assertEquals(2, gateway.signals.size)
            val overflowSignal = assertIs<AdapterSignal.HardFail>(gateway.signals[0].second)
            assertEquals("http503", overflowSignal.reason)
            assertIs<AdapterSignal.Ok>(gateway.signals[1].second)
        }
    }

    @Test
    fun smart_overflow_cancellation_keeps_overflow_host_for_zombie_attribution() {
        runBlocking {
            val gateway =
                RecordingGateway().apply {
                    nextAdmission = NetworkGateway.Admission.WaitSignal(bucketId = "host:backend", reason = "busy")
                }
            val enteredGithub = CompletableDeferred<Unit>()
            val selectedHosts = mutableListOf<String>()
            val fetcher =
                fetcher(
                    gateway = gateway,
                    tokenStore = FakeTokenStore("overflow-token"),
                    smartOverflowEnabled = true,
                    githubFetch = {
                        enteredGithub.complete(Unit)
                        delay(60_000L)
                        GithubWindowResponse.Success(emptyList())
                    },
                )

            val job =
                async {
                    fetcher.fetchWindow(
                        testApp(),
                        CONTEXT,
                        onHostSelected = { selectedHosts += it },
                    )
                }
            enteredGithub.await()
            job.cancel()
            var cancelled = false
            try {
                job.await()
            } catch (_: CancellationException) {
                cancelled = true
            }

            assertTrue(cancelled)
            assertEquals(listOf(UpdateEgress.GITHUB_HOST), selectedHosts)
            assertEquals(
                listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST),
                gateway.admissions.map { it.host },
            )
            assertEquals(0, gateway.active)
            assertEquals(1, gateway.releaseCount)
            assertEquals(
                AdapterSignal.TerminalKind.CleanCancelled,
                assertIs<AdapterSignal.TargetTerminal>(gateway.signals.single().second).kind,
            )
        }
    }

    @Test
    fun unauthenticated_backend_wait_signal_never_overflows_to_anonymous_github() {
        runBlocking {
            val gateway =
                RecordingGateway().apply {
                    waitReasonOnLease = TaskWaitReason.WaitingSlot
                }
            val selectedHosts = mutableListOf<String>()
            val waits = mutableListOf<TaskWaitReason>()
            var githubCalls = 0
            var backendCalls = 0
            val fetcher =
                fetcher(
                    gateway = gateway,
                    smartOverflowEnabled = true,
                    backendFetch = {
                        backendCalls += 1
                        Result.success(emptyList())
                    },
                    githubFetch = {
                        githubCalls += 1
                        GithubWindowResponse.Success(emptyList())
                    },
                )

            val result =
                fetcher.fetchWindowWithCallbacks(
                    app = testApp(),
                    context = CONTEXT,
                    onHostSelected = { selectedHosts += it },
                    onWait = { waits += it },
                    onGranted = {},
                )

            assertTrue(assertIs<WindowFetchResult.Releases>(result).releases.isEmpty())
            assertEquals(listOf(TaskWaitReason.WaitingSlot), waits)
            assertEquals(0, githubCalls, "an unauthenticated backend wait must not spend anonymous GitHub quota")
            assertEquals(1, backendCalls)
            assertEquals(
                listOf(UpdateEgress.BACKEND_HOST),
                gateway.admissions.map { it.host },
            )
            assertEquals(listOf(UpdateEgress.BACKEND_HOST), selectedHosts)
        }
    }

    @Test
    fun authenticated_overflow_failure_is_reused_after_backend_switch_hop_without_second_github_request() {
        runBlocking {
            val gateway =
                RecordingGateway().apply {
                    nextAdmission = NetworkGateway.Admission.WaitSignal(bucketId = "host:backend", reason = "busy")
                }
            val selectedHosts = mutableListOf<String>()
            val waits = mutableListOf<TaskWaitReason>()
            var githubCalls = 0
            var backendCalls = 0
            val fetcher =
                fetcher(
                    gateway = gateway,
                    tokenStore = FakeTokenStore("overflow-token"),
                    smartOverflowEnabled = true,
                    backendFetch = {
                        backendCalls += 1
                        Result.failure(BackendException(503))
                    },
                    githubFetch = {
                        githubCalls += 1
                        GithubWindowResponse.NotFound
                    },
                )

            val result =
                fetcher.fetchWindowWithCallbacks(
                    app = testApp(),
                    context = CONTEXT,
                    onHostSelected = { selectedHosts += it },
                    onWait = { waits += it },
                    onGranted = {},
                )

            val failed = assertIs<WindowFetchResult.TerminalFailure>(result)
            assertEquals(FailureCode.TargetNotFound, failed.failure.code)
            assertEquals(1, githubCalls, "the overflow GitHub 404 result must be reused, not requested twice")
            assertEquals(1, backendCalls)
            assertEquals(
                listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST, UpdateEgress.BACKEND_HOST),
                gateway.admissions.map { it.host },
            )
            assertEquals(
                listOf(UpdateEgress.GITHUB_HOST, UpdateEgress.BACKEND_HOST, UpdateEgress.BACKEND_HOST),
                selectedHosts,
            )
            assertEquals(listOf(TaskWaitReason.RetryingHop), waits)
            assertEquals(0, gateway.active)
            assertEquals(2, gateway.releaseCount)
            val overflowSignal = assertIs<AdapterSignal.TargetTerminal>(gateway.signals[0].second)
            assertEquals(AdapterSignal.TerminalKind.TargetNotFound, overflowSignal.kind)
            val backendSignal = assertIs<AdapterSignal.HardFail>(gateway.signals[1].second)
            assertEquals("http503", backendSignal.reason)
        }
    }

    @Suppress("LongParameterList")
    private fun fetcher(
        gateway: NetworkGateway,
        tokenStore: FakeTokenStore = FakeTokenStore(),
        tracker: CredentialGenerationTracker = CredentialGenerationTracker(tokenStore, FakeHostTokenRepository()),
        githubClient: HttpClient = createPlatformHttpClient(OFFLINE_PROXY),
        smartOverflowEnabled: Boolean = false,
        backendFetch: suspend (
            RepoWindowTarget,
        ) -> Result<List<zed.rainxch.core.data.dto.ReleaseNetwork>> = {
            Result.failure(BackendException(500))
        },
        githubFetch: (suspend (RepoWindowTarget) -> GithubWindowResponse)? = null,
        forgejoFetch: suspend (
            String,
            RepoWindowTarget,
        ) -> Result<List<zed.rainxch.core.data.dto.ReleaseNetwork>> = { _, _ ->
            Result.failure(Exception("HTTP 500: Error"))
        },
    ): GatewayWindowFetcher =
        if (githubFetch != null) {
            GatewayWindowFetcher(
                backendApiClient = BackendApiClient(MutableStateFlow(OFFLINE_PROXY), tokenStore),
                githubClient = { githubClient },
                forgejoClientRegistry = ForgejoClientRegistry(MutableStateFlow(OFFLINE_PROXY), FakeHostTokenRepository()),
                gateway = gateway,
                updateEgress = UpdateEgress(tracker),
                logger = NoopLogger,
                smartOverflowEnabled = smartOverflowEnabled,
                backendFetch = backendFetch,
                githubFetch = githubFetch,
                forgejoFetch = forgejoFetch,
            )
        } else {
            GatewayWindowFetcher(
                backendApiClient = BackendApiClient(MutableStateFlow(OFFLINE_PROXY), tokenStore),
                githubClient = { githubClient },
                forgejoClientRegistry = ForgejoClientRegistry(MutableStateFlow(OFFLINE_PROXY), FakeHostTokenRepository()),
                gateway = gateway,
                updateEgress = UpdateEgress(tracker),
                logger = NoopLogger,
                smartOverflowEnabled = smartOverflowEnabled,
                backendFetch = backendFetch,
                forgejoFetch = forgejoFetch,
            )
        }

    private class RecordingGateway : NetworkGateway {
        val admissions = mutableListOf<NetworkEgress>()
        val activeAtAdmission = mutableListOf<Int>()
        val activeAtSignal = mutableListOf<Int>()
        val signals = mutableListOf<Pair<NetworkEgress, AdapterSignal>>()
        var active = 0
            private set
        var releaseCount = 0
            private set
        var nextAdmission: NetworkGateway.Admission? = null
        var waitReasonOnLease: TaskWaitReason? = null
        private var nextLeaseId = 1L

        override val config: NetworkGatewayConfig = NetworkGatewayConfig()
        override val availabilitySignals: SharedFlow<Unit> = MutableSharedFlow()
        override val statusFlow: StateFlow<GatewayUiStatus> = MutableStateFlow(GatewayUiStatus())
        override val networkGeneration: Long = 0L

        override suspend fun admit(
            egress: NetworkEgress,
            context: NetworkAttemptContext,
        ): NetworkGateway.Admission {
            admissions += egress
            activeAtAdmission += active
            nextAdmission?.let { preset ->
                nextAdmission = null
                return preset
            }
            active += 1
            return NetworkGateway.Admission.Grant(NetworkGateway.Lease(nextLeaseId++))
        }

        override suspend fun release(lease: NetworkGateway.Lease) {
            releaseCount += 1
            active = maxOf(0, active - 1)
        }

        override suspend fun <T> withLease(
            egress: NetworkEgress,
            context: NetworkAttemptContext,
            onWait: (TaskWaitReason) -> Unit,
            onGranted: () -> Unit,
            block: suspend () -> T,
        ): NetworkGateway.LeaseOutcome<T> {
            waitReasonOnLease?.let(onWait)
            return when (val admission = admit(egress, context)) {
                is NetworkGateway.Admission.Grant -> {
                    try {
                        onGranted()
                        NetworkGateway.LeaseOutcome.Executed(block())
                    } finally {
                        release(admission.lease)
                    }
                }

                else -> {
                    NetworkGateway.LeaseOutcome.Refused(admission)
                }
            }
        }

        override suspend fun reportSignal(
            egress: NetworkEgress,
            signal: AdapterSignal,
            context: NetworkAttemptContext?,
        ) {
            activeAtSignal += active
            signals += egress to signal
        }

        override suspend fun acquireAuthFreeze(
            scope: AuthFreezeLease.Scope,
            timeoutMs: Long,
        ): AuthFreezeLease =
            object : AuthFreezeLease {
                override val scope: AuthFreezeLease.Scope = scope
                override val isActive: Boolean = false

                override suspend fun release() = Unit
            }

        override suspend fun onNetworkGenerationChanged() = Unit

        override suspend fun resetSoftState() = Unit

        override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = true
    }

    @Test
    fun unauthenticated_backend_404_reports_target_terminal_and_400_reports_soft_glitch() =
        runBlocking {
            val gateway = RecordingGateway()
            val anonFetcher =
                fetcher(
                    gateway = gateway,
                    backendFetch = { Result.failure(BackendException(404)) },
                )
            val r404 = anonFetcher.fetchWindow(testApp(), CONTEXT, onHostSelected = {})
            assertIs<WindowFetchResult.TerminalFailure>(r404)
            assertEquals(
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.TargetNotFound),
                gateway.signals.last().second,
            )

            val badReqGateway = RecordingGateway()
            val badReqFetcher =
                fetcher(
                    gateway = badReqGateway,
                    backendFetch = { Result.failure(BackendException(400)) },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )
            val r400 = badReqFetcher.fetchWindow(testApp(), CONTEXT, onHostSelected = {})
            assertIs<WindowFetchResult.Releases>(r400)
            val firstSignal = assertIs<AdapterSignal.SoftGlitch>(badReqGateway.signals.first().second)
            assertEquals("http400", firstSignal.reason)
        }

    private companion object {
        val CONTEXT = NetworkAttemptContext(operationId = "op-1", owner = "tests", attemptId = "hop")
    }
}
