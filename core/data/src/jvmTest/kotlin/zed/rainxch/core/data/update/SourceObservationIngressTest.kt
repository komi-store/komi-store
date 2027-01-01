package zed.rainxch.core.data.update

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import zed.rainxch.core.data.repository.RateLimitRepositoryImpl
import zed.rainxch.core.data.scheduling.CredentialGenerationTracker
import zed.rainxch.core.data.scheduling.DefaultEgressCooldownSource
import zed.rainxch.core.data.scheduling.DefaultNetworkGateway
import zed.rainxch.core.data.scheduling.FakeHostTokenRepository
import zed.rainxch.core.data.scheduling.FakeMonotonicClock
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.RepoWindowTarget
import zed.rainxch.core.data.scheduling.UpdateEgress
import zed.rainxch.core.data.scheduling.UpdateWindowFetcher
import zed.rainxch.core.data.scheduling.WindowFetchResult
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import zed.rainxch.core.domain.scheduling.UserRetry
import zed.rainxch.core.domain.update.ObservationFetchOptions
import zed.rainxch.core.domain.update.RepoObservationTarget
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals

class SourceObservationIngressTest {
    private val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L, initialWallMs = 1_760_000_000_000L)
    private val rateLimits = RateLimitRepositoryImpl()
    private val credentials = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
    private val gateway = DefaultNetworkGateway(DefaultEgressCooldownSource(rateLimits, credentials, clock), clock)
    private val fetcher = GithubOnlyFetcher(gateway, UpdateEgress(credentials))

    @Test
    fun only_a_check_the_user_waits_for_announces_a_used_up_github_limit() =
        withIngress { ingress ->
            val announced = mutableListOf<RateLimitInfo>()
            val collector =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    rateLimits.rateLimitExhaustedEvent.collect { announced += it }
                }
            val lastAllowedAnswer = RateLimitInfo(60, 0, resetTimestamp = 1_760_003_600L)
            rateLimits.updateRateLimit(lastAllowedAnswer, notifyExhausted = false)

            ingress.fetchWindow(target("automatic"), ObservationFetchOptions(demand = TaskDemand.NormalProgress))
            yield()
            assertEquals(emptyList(), announced)

            ingress.fetchWindow(target("refreshed"), ObservationFetchOptions(demand = TaskDemand.ForegroundNeeded, userInitiated = true))
            yield()
            assertEquals(listOf(lastAllowedAnswer), announced)
            collector.cancel()
        }

    @Test
    fun a_check_started_by_the_user_passes_a_pause_only_as_a_retry() =
        withIngress { ingress ->
            val options = ObservationFetchOptions(demand = TaskDemand.ForegroundNeeded, userInitiated = true)

            ingress.fetchWindow(target("refreshed"), options)
            withContext(UserRetry) { ingress.fetchWindow(target("retried"), options) }

            assertEquals(listOf(false, true), fetcher.contexts.map { it.effectiveUserTappedRetry() })
        }

    private fun target(repo: String) = RepoObservationTarget(owner = "o", repo = repo)

    private fun withIngress(block: suspend CoroutineScope.(SourceObservationIngress) -> Unit) =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                block(SourceObservationIngress(fetcher, gateway, clock, scope))
            } finally {
                scope.cancel()
            }
        }

    private class GithubOnlyFetcher(
        private val gateway: NetworkGateway,
        private val egress: UpdateEgress,
    ) : UpdateWindowFetcher {
        val contexts = CopyOnWriteArrayList<NetworkAttemptContext>()

        override suspend fun fetchRawWindowWithCallbacks(
            target: RepoWindowTarget,
            context: NetworkAttemptContext,
            onHostSelected: (String) -> Unit,
            onWait: (TaskWaitReason) -> Unit,
            onGranted: () -> Unit,
            beforeNetwork: suspend () -> Boolean,
        ): WindowFetchResult {
            contexts += context
            gateway.withLease(egress.github(), context) {}
            return WindowFetchResult.CheckDisabled
        }
    }
}
