package zed.rainxch.core.data.scheduling

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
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
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.RateLimitedException
import zed.rainxch.core.data.network.createPlatformHttpClient
import zed.rainxch.core.data.repository.GithubWindowResponse
import zed.rainxch.core.data.repository.NoopLogger
import zed.rainxch.core.data.repository.OFFLINE_PROXY
import zed.rainxch.core.data.repository.testApp
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GatewayWindowFetcherTest {
    @Test
    fun hop_lease_is_released_before_reporting_signal_and_before_next_hop_admission(): Unit =
        runBlocking {
            val gateway = RecordingGateway()
            val fetcher =
                fetcher(
                    gateway = gateway,
                    backendFetch = { Result.failure(BackendException(503)) },
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val hop0 = fetcher.fetchHop(testApp(), hopIndex = 0, context = CONTEXT)
            assertIs<WindowHopResult.SwitchHop>(hop0)
            assertEquals(listOf(UpdateEgress.BACKEND_HOST), gateway.admissions.map { it.host })
            assertEquals(0, gateway.active)
            assertEquals(listOf(0), gateway.activeAtSignal)
            assertIs<AdapterSignal.HardFail>(gateway.signals.single().second)

            val hop1 = fetcher.fetchHop(testApp(), hopIndex = 1, context = CONTEXT)
            assertIs<WindowHopResult.Releases>(hop1)
            assertEquals(listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST), gateway.admissions.map { it.host })
            assertEquals(listOf(0, 0), gateway.activeAtAdmission)
            assertEquals(0, gateway.active)
            assertIs<AdapterSignal.Ok>(gateway.signals.last().second)
        }

    @Test
    fun refused_hop_returns_verdict_immediately_without_holding_lease_or_calling_upstream() =
        runBlocking {
            val gateway =
                RecordingGateway().apply {
                    nextAdmission = NetworkGateway.Admission.WaitSignal(bucketId = "host:backend", reason = "busy")
                }
            var backendCalled = false
            val fetcher =
                fetcher(
                    gateway = gateway,
                    backendFetch = {
                        backendCalled = true
                        Result.success(emptyList())
                    },
                )

            val result = fetcher.fetchHop(testApp(), hopIndex = 0, context = CONTEXT)

            val wait = assertIs<WindowHopResult.WaitSignal>(result)
            assertEquals("host:backend", wait.bucketId)
            assertEquals(1, gateway.admissions.size)
            assertEquals(0, gateway.releaseCount)
            assertTrue(!backendCalled)
        }

    @Test
    fun backend_404_three_way_classification_distinguishes_signed_in_vs_anonymous_and_authoritative_404() =
        runBlocking {
            val gateway = RecordingGateway()
            val tokenStore = FakeTokenStore(initialToken = "gho_authed")
            val authedFetcher =
                fetcher(
                    gateway = gateway,
                    tokenStore = tokenStore,
                    backendFetch = { Result.failure(BackendException(404)) },
                    githubFetch = { GithubWindowResponse.NotFound },
                )

            // Signed-in Backend 404 -> SoftGlitch("hopMissFallbackable") + SwitchHop to GitHub!
            val signedInBackend404 = authedFetcher.fetchHop(testApp(), hopIndex = 0, context = CONTEXT)
            assertIs<WindowHopResult.SwitchHop>(signedInBackend404)
            val backendSignal = assertIs<AdapterSignal.SoftGlitch>(gateway.signals.last().second)
            assertEquals("hopMissFallbackable", backendSignal.reason)

            // Authoritative GitHub 404 -> TargetTerminal(TargetNotFound) + TerminalFailure(TargetNotFound)!
            val github404 = authedFetcher.fetchHop(testApp(), hopIndex = 1, context = CONTEXT)
            assertEquals(FailureCode.TargetNotFound, assertIs<WindowHopResult.TerminalFailure>(github404).failure.code)
            val ghSignal = assertIs<AdapterSignal.TargetTerminal>(gateway.signals.last().second)
            assertEquals(AdapterSignal.TerminalKind.TargetNotFound, ghSignal.kind)

            // Anonymous Backend 404 -> TargetTerminal(TargetNotFound) + TerminalFailure(TargetNotFound), no switch!
            val anonGateway = RecordingGateway()
            val anonFetcher =
                fetcher(
                    gateway = anonGateway,
                    tokenStore = FakeTokenStore(initialToken = null),
                    backendFetch = { Result.failure(BackendException(404)) },
                )
            val anonBackend404 = anonFetcher.fetchHop(testApp(), hopIndex = 0, context = CONTEXT)
            assertEquals(FailureCode.TargetNotFound, assertIs<WindowHopResult.TerminalFailure>(anonBackend404).failure.code)
            val anonSignal = assertIs<AdapterSignal.TargetTerminal>(anonGateway.signals.last().second)
            assertEquals(AdapterSignal.TerminalKind.TargetNotFound, anonSignal.kind)
        }

    @Test
    fun github_fake_200_html_hijack_reports_hard_fail() =
        runBlocking {
            val gateway = RecordingGateway()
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
                val result = fetcher.fetchHop(testApp(), hopIndex = 1, context = CONTEXT)

                val failed = assertIs<WindowHopResult.TerminalFailure>(result)
                assertEquals(FailureCode.NetworkUnreachable, failed.failure.code)
                assertEquals("fake200HtmlHijack", failed.failure.detail)
                val signal = assertIs<AdapterSignal.HardFail>(gateway.signals.single().second)
                assertEquals("fake200HtmlHijack", signal.reason)
            } finally {
                htmlClient.close()
            }
        }

    @Test
    fun backend_429_reports_rate_limited_and_switches_to_github_while_401_terminates_auth_required() =
        runBlocking {
            val gateway = RecordingGateway()
            val rateLimitedFetcher =
                fetcher(
                    gateway = gateway,
                    backendFetch = {
                        Result.failure(
                            RateLimitedException(
                                retryAfterSeconds = 120L,
                                httpDateHeader = "Wed, 21 Oct 2015 07:28:00 GMT",
                            ),
                        )
                    },
                )

            val hop0 = rateLimitedFetcher.fetchHop(testApp(), hopIndex = 0, context = CONTEXT)
            assertEquals(FailureCode.CooldownActive, assertIs<WindowHopResult.SwitchHop>(hop0).code)
            assertIs<AdapterSignal.RateLimited>(gateway.signals.last().second)

            val unauthorizedFetcher =
                fetcher(
                    gateway = gateway,
                    githubFetch = { GithubWindowResponse.Unauthorized },
                )
            val hop1 = unauthorizedFetcher.fetchHop(testApp(), hopIndex = 1, context = CONTEXT)
            assertEquals(FailureCode.AuthRequired, assertIs<WindowHopResult.TerminalFailure>(hop1).failure.code)
            assertEquals(
                AdapterSignal.TerminalKind.Unauthorized,
                assertIs<AdapterSignal.TargetTerminal>(gateway.signals.last().second).kind,
            )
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
            assertEquals(1, fetcher.routeFor(app).size)
            val result = fetcher.fetchHop(app, hopIndex = 0, context = CONTEXT)

            assertEquals(FailureCode.TargetNotFound, assertIs<WindowHopResult.TerminalFailure>(result).failure.code)
            assertEquals("codeberg.org", gateway.admissions.single().host)
            assertEquals("forgejo:codeberg.org:auth#1", gateway.admissions.single().credentialGroup)
            assertEquals(
                AdapterSignal.TerminalKind.TargetNotFound,
                assertIs<AdapterSignal.TargetTerminal>(gateway.signals.single().second).kind,
            )
        }

    @Test
    fun smart_overflow_routes_to_healthy_idle_hop_and_updates_selected_host() {
        runBlocking {
            val gateway =
                RecordingGateway().apply {
                    nextAdmission = NetworkGateway.Admission.WaitSignal(bucketId = "host:backend", reason = "busy")
                }
            val selectedHosts = mutableListOf<String>()
            val fetcher =
                fetcher(
                    gateway = gateway,
                    smartOverflowEnabled = true,
                    githubFetch = { GithubWindowResponse.Success(emptyList()) },
                )

            val result =
                fetcher.fetchHop(
                    app = testApp(),
                    hopIndex = 0,
                    context = CONTEXT,
                    onHostSelected = { selectedHosts += it },
                )

            assertIs<WindowHopResult.Releases>(result)
            assertEquals(listOf(UpdateEgress.BACKEND_HOST, UpdateEgress.GITHUB_HOST), gateway.admissions.map { it.host })
            assertEquals(listOf(UpdateEgress.GITHUB_HOST), selectedHosts)
            assertEquals(0, gateway.active)
        }
    }

    @Test
    fun smart_overflow_failure_falls_back_to_primary_wait_signal_and_restores_primary_host() {
        runBlocking {
            val gateway =
                RecordingGateway().apply {
                    nextAdmission = NetworkGateway.Admission.WaitSignal(bucketId = "host:backend", reason = "busy")
                }
            val selectedHosts = mutableListOf<String>()
            val fetcher =
                fetcher(
                    gateway = gateway,
                    smartOverflowEnabled = true,
                    githubFetch = { GithubWindowResponse.ServerError(503) },
                )

            val result =
                fetcher.fetchHop(
                    app = testApp(),
                    hopIndex = 0,
                    context = CONTEXT,
                    onHostSelected = { selectedHosts += it },
                )

            val wait = assertIs<WindowHopResult.WaitSignal>(result)
            assertEquals("host:backend", wait.bucketId)
            assertEquals(listOf(UpdateEgress.GITHUB_HOST, UpdateEgress.BACKEND_HOST), selectedHosts)
            assertEquals(0, gateway.active)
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
                    smartOverflowEnabled = true,
                    githubFetch = {
                        enteredGithub.complete(Unit)
                        delay(60_000L)
                        GithubWindowResponse.Success(emptyList())
                    },
                )

            val job =
                async {
                    fetcher.fetchHop(
                        app = testApp(),
                        hopIndex = 0,
                        context = CONTEXT,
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
            assertEquals(UpdateEgress.GITHUB_HOST, selectedHosts.last())
            assertEquals(0, gateway.active)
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
            zed.rainxch.core.data.local.db.entities.InstalledAppEntity,
        ) -> Result<List<zed.rainxch.core.data.dto.ReleaseNetwork>> = {
            Result.failure(BackendException(500))
        },
        githubFetch: (suspend (zed.rainxch.core.data.local.db.entities.InstalledAppEntity) -> GithubWindowResponse)? = null,
        forgejoFetch: suspend (
            String,
            zed.rainxch.core.data.local.db.entities.InstalledAppEntity,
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

    private companion object {
        val CONTEXT = NetworkAttemptContext(operationId = "op-1", owner = "tests", attemptId = "hop")
    }
}
