package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.network.BackendRateLimitTracker
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskDemand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GatewayStatusRecoveryTest {
    @Test
    fun tokenStoreLoginAutomaticallyClearsAnonymousDirectRestrictedWithoutApiTraffic() =
        runBlocking {
            val gatewayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val tokenStore = FakeTokenStore(initialToken = null)
                val hostTokens = FakeHostTokenRepository()
                val rateLimits = FakeRateLimitRepository()
                val tracker = CredentialGenerationTracker(tokenStore, hostTokens, scope = gatewayScope)
                val cooldownSource =
                    DefaultEgressCooldownSource(
                        rateLimitRepository = rateLimits,
                        credentialTracker = tracker,
                        monotonicClock = clock,
                        backendSnapshotProvider = { BackendRateLimitTracker.Snapshot() },
                        scope = gatewayScope,
                    )
                val gateway =
                    DefaultNetworkGateway(
                        cooldownSource = cooldownSource,
                        monotonicClock = clock,
                        reporter = RecordingDiagnosticReporter(),
                        scope = gatewayScope,
                    )

                val anonEgress =
                    NetworkEgress(
                        host = "api.github.com",
                        credentialGroup = gateway.githubCredentialGroup(),
                        source = NetworkSource.Browse,
                        trafficClass = NetworkTrafficClass.InteractiveUi,
                    )
                val context =
                    NetworkAttemptContext(
                        owner = "HomeRepo",
                        operationId = "browse-direct",
                        demand = TaskDemand.ForegroundNeeded,
                    )

                val admission = gateway.admit(anonEgress, context)
                val refused = assertIs<NetworkGateway.Admission.FailFast>(admission)
                assertEquals(FailureCode.AuthRequired, refused.code)
                assertTrue(gateway.statusFlow.value.isAnonymousDirectRestricted)

                tokenStore.save(GithubDeviceTokenSuccessDto(accessToken = "gho_fresh_device_token", tokenType = "bearer"))

                withTimeout(5_000L) {
                    while (gateway.statusFlow.value.isAnonymousDirectRestricted) {
                        delay(10L)
                    }
                }
                assertFalse(gateway.statusFlow.value.isAnonymousDirectRestricted)
                assertTrue(gateway.githubCredentialGroup().contains(":auth#"))
            } finally {
                gatewayScope.cancel()
            }
        }

    @Test
    fun authFreezeReleaseClearsAnonymousDirectRestrictedOnceSignedIn() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val tokenStore = FakeTokenStore(initialToken = null)
            val hostTokens = FakeHostTokenRepository()
            val tracker = CredentialGenerationTracker(tokenStore, hostTokens, scope = null)
            val cooldownSource =
                DefaultEgressCooldownSource(
                    rateLimitRepository = FakeRateLimitRepository(),
                    credentialTracker = tracker,
                    monotonicClock = clock,
                    backendSnapshotProvider = { BackendRateLimitTracker.Snapshot() },
                    scope = null,
                )
            val gateway =
                DefaultNetworkGateway(
                    cooldownSource = cooldownSource,
                    monotonicClock = clock,
                    reporter = RecordingDiagnosticReporter(),
                    scope = null,
                )

            val admission =
                gateway.admit(
                    egress =
                        NetworkEgress(
                            host = "api.github.com",
                            credentialGroup = gateway.githubCredentialGroup(),
                            source = NetworkSource.Details,
                            trafficClass = NetworkTrafficClass.InteractiveUi,
                        ),
                    context =
                        NetworkAttemptContext(
                            owner = "DetailsRepo",
                            operationId = "details-direct",
                            demand = TaskDemand.ForegroundNeeded,
                        ),
                )
            assertIs<NetworkGateway.Admission.FailFast>(admission)
            assertTrue(gateway.statusFlow.value.isAnonymousDirectRestricted)

            val freeze = gateway.acquireAuthFreeze(AuthFreezeLease.Scope.GitHubApi, timeoutMs = 10_000L)
            tracker.applyGithubToken("gho_oauth_token")
            freeze.release()

            assertFalse(gateway.statusFlow.value.isAnonymousDirectRestricted)
        }

    @Test
    fun cooldownNaturallyExpiresAndRefreshesStatusFlowToZeroWithoutTraffic() =
        runBlocking {
            val gatewayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 10_000L)
                val timerScheduled = CompletableDeferred<Long>()
                val timerRelease = CompletableDeferred<Unit>()
                val tokenStore = FakeTokenStore(initialToken = "gho_active")
                val tracker = CredentialGenerationTracker(tokenStore, FakeHostTokenRepository(), scope = null)
                val cooldownSource =
                    DefaultEgressCooldownSource(
                        rateLimitRepository = FakeRateLimitRepository(),
                        credentialTracker = tracker,
                        monotonicClock = clock,
                        backendSnapshotProvider = { BackendRateLimitTracker.Snapshot() },
                        scope = null,
                    )
                val gateway =
                    DefaultNetworkGateway(
                        cooldownSource = cooldownSource,
                        monotonicClock = clock,
                        reporter = RecordingDiagnosticReporter(),
                        scope = gatewayScope,
                        delayFn = { waitMs ->
                            timerScheduled.complete(waitMs)
                            timerRelease.await()
                        },
                    )

                val egress =
                    NetworkEgress(
                        host = "api.github.com",
                        credentialGroup = gateway.githubCredentialGroup(),
                        source = NetworkSource.Browse,
                        trafficClass = NetworkTrafficClass.InteractiveUi,
                    )
                gateway.reportSignal(
                    egress = egress,
                    signal = AdapterSignal.RateLimited(retryAfterSeconds = 60L),
                    context =
                        NetworkAttemptContext(
                            owner = "HomeRepo",
                            operationId = "rate-limited-call",
                            demand = TaskDemand.ForegroundNeeded,
                        ),
                )

                assertEquals(1, gateway.statusFlow.value.activeCooldowns)
                val scheduledWaitMs = withTimeout(5_000L) { timerScheduled.await() }
                assertEquals(60_000L, scheduledWaitMs)

                clock.advanceMs(scheduledWaitMs)
                timerRelease.complete(Unit)

                withTimeout(5_000L) {
                    while (gateway.statusFlow.value.activeCooldowns > 0) {
                        delay(10L)
                    }
                }
                assertEquals(0, gateway.statusFlow.value.activeCooldowns)
            } finally {
                gatewayScope.cancel()
            }
        }
}
