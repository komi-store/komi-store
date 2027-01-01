package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.network.BackendRateLimitTracker
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.repository.RateLimitRepositoryImpl
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.scheduling.TaskDemand
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EgressCooldownProxyClearTest {
    @AfterTest
    fun resetBackendTracker() {
        BackendRateLimitTracker.clear()
    }

    @Test
    fun proxy_change_clears_anon_github_and_backend_ip_cooldowns_while_mirror_change_preserves_them() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 10_000L, initialWallMs = 1_700_000_000_000L)
            val rateLimits = RateLimitRepositoryImpl()
            val tokenStore = FakeTokenStore(initialToken = null)
            val credentials = CredentialGenerationTracker(tokenStore, FakeHostTokenRepository())
            val cooldownSource = DefaultEgressCooldownSource(rateLimits, credentials, clock)
            val gateway =
                DefaultNetworkGateway(
                    cooldownSource = cooldownSource,
                    monotonicClock = clock,
                )

            val resetEpoch = (clock.wallNowMs() / 1_000L) + 1_800L
            rateLimits.updateRateLimit(
                RateLimitInfo(limit = 60, remaining = 0, resetTimestamp = resetEpoch, resource = "core"),
                notifyExhausted = true,
            )
            BackendRateLimitTracker.updateSnapshotForTest(
                BackendRateLimitTracker.Snapshot(
                    remaining = 0,
                    resetEpochSec = resetEpoch,
                    isRateLimited = true,
                    recordedAtEpochMs = clock.wallNowMs(),
                ),
            )

            val anonGithub =
                NetworkEgress(
                    host = "api.github.com",
                    credentialGroup = credentials.githubCredentialGroup(),
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    source = NetworkSource.Browse,
                    sourceKey = "api.github.com",
                )
            val backend =
                NetworkEgress(
                    host = UpdateEgress.BACKEND_HOST,
                    credentialGroup = "backend",
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    source = NetworkSource.Browse,
                    sourceKey = "backend",
                )

            assertNotNull(cooldownSource.activeCooldownFor(anonGithub, clock.nowMs()))
            assertNotNull(cooldownSource.activeCooldownFor(backend, clock.nowMs()))

            // Mirror change must NOT clear IP-level cooldowns.
            gateway.notifyNetworkChanged(ProxyManager.REASON_MIRROR_CHANGED)
            assertNotNull(cooldownSource.activeCooldownFor(anonGithub, clock.nowMs()))
            assertNotNull(cooldownSource.activeCooldownFor(backend, clock.nowMs()))

            // Proxy change MUST clear both anon GitHub IP cooldown and backend IP cooldown.
            gateway.notifyNetworkChanged(ProxyManager.REASON_PROXY_CHANGED)
            assertNull(rateLimits.getCurrentRateLimit())
            assertNull(cooldownSource.activeCooldownFor(anonGithub, clock.nowMs()))
            assertNull(cooldownSource.activeCooldownFor(backend, clock.nowMs()))
            assertEquals(0, gateway.statusFlow.value.activeCooldowns)

            val admission =
                gateway.admit(
                    backend,
                    NetworkAttemptContext(operationId = "after-proxy", owner = "test", demand = TaskDemand.ForegroundNeeded),
                )
            assertTrue(admission is NetworkGateway.Admission.Grant)
            gateway.release(admission.lease)
        }

    @Test
    fun proxy_change_clears_backend_cooldown_when_signed_in_but_preserves_github_token_cooldown(): Unit =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 10_000L, initialWallMs = 1_700_000_000_000L)
            val rateLimits = RateLimitRepositoryImpl()
            val tokenStore = FakeTokenStore(initialToken = "gho_signed_in")
            val credentials = CredentialGenerationTracker(tokenStore, FakeHostTokenRepository())
            val cooldownSource = DefaultEgressCooldownSource(rateLimits, credentials, clock)
            val gateway =
                DefaultNetworkGateway(
                    cooldownSource = cooldownSource,
                    monotonicClock = clock,
                )

            val resetEpoch = (clock.wallNowMs() / 1_000L) + 1_800L
            val authGithub =
                NetworkEgress(
                    host = "api.github.com",
                    credentialGroup = credentials.githubCredentialGroup(),
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    source = NetworkSource.Browse,
                    sourceKey = "api.github.com",
                )
            val backend =
                NetworkEgress(
                    host = UpdateEgress.BACKEND_HOST,
                    credentialGroup = "backend",
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    source = NetworkSource.Browse,
                    sourceKey = "backend",
                )

            // Case 1: Signed-in user hits backend IP rate limit -> proxy change clears it.
            rateLimits.updateRateLimit(
                RateLimitInfo(limit = 0, remaining = 0, resetTimestamp = 0L, resource = "backend", retryAfterSeconds = 120L),
                notifyExhausted = true,
            )
            assertNotNull(cooldownSource.activeCooldownFor(backend, clock.nowMs()))
            gateway.notifyNetworkChanged(ProxyManager.REASON_PROXY_CHANGED)
            assertNull(rateLimits.getCurrentRateLimit(), "Signed-in backend IP limit must clear on proxy change")
            assertNull(cooldownSource.activeCooldownFor(backend, clock.nowMs()))

            // Case 2: Signed-in user hits GitHub account token core rate limit -> proxy change MUST preserve it.
            rateLimits.updateRateLimit(
                RateLimitInfo(limit = 5_000, remaining = 0, resetTimestamp = resetEpoch, resource = "core"),
                notifyExhausted = true,
            )
            assertNotNull(cooldownSource.activeCooldownFor(authGithub, clock.nowMs()))
            gateway.notifyNetworkChanged(ProxyManager.REASON_PROXY_CHANGED)
            assertNotNull(
                rateLimits.getCurrentRateLimit(),
                "Signed-in GitHub token rate limit must survive proxy change",
            )
            assertNotNull(
                cooldownSource.activeCooldownFor(authGithub, clock.nowMs()),
                "Account-scoped GitHub cooldown must remain active after proxy change",
            )
        }
}
