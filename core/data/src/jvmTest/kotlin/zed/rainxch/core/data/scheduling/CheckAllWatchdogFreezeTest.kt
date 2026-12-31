package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskHandle
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.TaskStage
import zed.rainxch.core.domain.scheduling.UpdateSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CheckAllWatchdogFreezeTest {
    @Test
    fun watchdog_is_renewed_when_every_unfinished_target_is_frozen() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val reporter = RecordingDiagnosticReporter()
                val runner =
                    CheckAllRunner(
                        inFlightCapProvider = { 1 },
                        zeroProgressTimeoutMs = 60L,
                        enabledPackages = { listOf(PackageTarget("pkg")) },
                        reporter = reporter,
                        sourceEffectiveCap = { 1 },
                        isTargetFrozen = { true },
                    )
                val job =
                    scope.launch {
                        runner.run(
                            operationId = "frozen-run",
                            isStopRequested = { false },
                            refreshPackagesSignal = Channel(Channel.CONFLATED),
                            onStageChange = {},
                            closeRefreshGate = { false },
                            registerChild = { _, _ -> UnfinishedHandle() },
                        )
                    }

                delay(250L)
                assertTrue(job.isActive, "an all-frozen check-all must keep renewing its watchdog")
                assertTrue(
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .none { it.fallbackKind == "ZeroProgressWatchdog" },
                    "an all-frozen check-all must not report zero-progress failure",
                )
                job.cancel()
                job.join()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun watchdog_still_fails_when_an_unfinished_target_is_not_frozen() =
        runBlocking {
            val reporter = RecordingDiagnosticReporter()
            val runner =
                CheckAllRunner(
                    inFlightCapProvider = { 1 },
                    zeroProgressTimeoutMs = 60L,
                    enabledPackages = { listOf(PackageTarget("pkg")) },
                    reporter = reporter,
                    sourceEffectiveCap = { 1 },
                    isTargetFrozen = { false },
                )
            val outcome =
                withTimeout(1_000L) {
                    runner.run(
                        operationId = "unfrozen-run",
                        isStopRequested = { false },
                        refreshPackagesSignal = Channel(Channel.CONFLATED),
                        onStageChange = {},
                        closeRefreshGate = { false },
                        registerChild = { _, _ -> UnfinishedHandle() },
                    )
                }

            val failed = assertIs<TaskOutcome.Failed>(outcome)
            assertEquals(FailureCode.ResourceStuck, failed.error.code)
            assertTrue(
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .any { it.fallbackKind == "ZeroProgressWatchdog" },
            )
        }

    @Test
    fun a_round_that_waits_for_the_next_request_window_finishes() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val reporter = RecordingDiagnosticReporter()
                // Three update checks fit into one window, so two of the five apps wait a full second for the next.
                val gateway =
                    realTimeGateway(scope, reporter, NetworkGatewayConfig(requestsPerWindow = 4, requestWindowMs = 1_000L))
                val runner =
                    CheckAllRunner(
                        inFlightCapProvider = { 5 },
                        zeroProgressTimeoutMs = 400L,
                        enabledPackages = { List(5) { PackageTarget("pkg-$it") } },
                        reporter = reporter,
                        sourceEffectiveCap = { 5 },
                        gateway = gateway,
                    )
                val outcome =
                    withTimeout(10_000L) {
                        runner.run(
                            operationId = "window-run",
                            isStopRequested = { false },
                            refreshPackagesSignal = Channel(Channel.CONFLATED),
                            onStageChange = {},
                            closeRefreshGate = { false },
                            registerChild = { target, _ ->
                                ControllableHandle().also { handle ->
                                    scope.launch { handle.complete(checkThrough(gateway, target.packageName)) }
                                }
                            },
                        )
                    }

                assertEquals(5, assertIs<TaskOutcome.Completed<UpdateSummary>>(outcome).value.completed)
            } finally {
                scope.cancel()
            }
        }

    @Test
    @Suppress("LongMethod")
    fun stale_watchdog_signal_after_progress_does_not_fail_a_healthy_round() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val reporter = RecordingDiagnosticReporter()
                val packages = mutableListOf(PackageTarget("pkg-a"))
                val refreshEntered = CompletableDeferred<Unit>()
                val refreshRelease = CompletableDeferred<Unit>()
                val handleA = ControllableHandle()
                val handleB = ControllableHandle()
                val handles = mapOf("pkg-a" to handleA, "pkg-b" to handleB)
                val firstProgress = CompletableDeferred<Unit>()
                var enabledCalls = 0
                val runner =
                    CheckAllRunner(
                        inFlightCapProvider = { 2 },
                        zeroProgressTimeoutMs = 30L,
                        enabledPackages = {
                            val call = ++enabledCalls
                            if (call == 2) {
                                refreshEntered.complete(Unit)
                                refreshRelease.await()
                            }
                            synchronized(packages) { packages.toList() }
                        },
                        reporter = reporter,
                        sourceEffectiveCap = { 2 },
                        isTargetFrozen = { false },
                    )
                val refreshSignal = Channel<Unit>(Channel.CONFLATED)
                val result =
                    scope.async {
                        runner.run(
                            operationId = "watchdog-epoch",
                            isStopRequested = { false },
                            refreshPackagesSignal = refreshSignal,
                            onStageChange = { stage ->
                                if (stage is TaskStage.Running && stage.completedCount == 1 && stage.totalCount == 2) {
                                    firstProgress.complete(Unit)
                                }
                            },
                            closeRefreshGate = { false },
                            registerChild = { target, _ -> handles.getValue(target.packageName) },
                        )
                    }

                handleA.awaitEntered.await()
                refreshSignal.trySend(Unit)
                withTimeout(1_000L) { refreshEntered.await() }
                synchronized(packages) { packages += PackageTarget("pkg-b") }
                handleA.complete(completedResult())
                delay(120L)
                refreshRelease.complete(Unit)
                withTimeout(1_000L) { firstProgress.await() }
                handleB.complete(completedResult())

                val outcome = withTimeout(2_000L) { result.await() }
                assertIs<TaskOutcome.Completed<*>>(outcome)
                assertTrue(
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .none { it.fallbackKind == "ZeroProgressWatchdog" },
                    "a leftover expired watchdog signal from before progress must be ignored",
                )
            } finally {
                scope.cancel()
            }
        }

    private fun realTimeGateway(
        scope: CoroutineScope,
        reporter: RecordingDiagnosticReporter,
        config: NetworkGatewayConfig,
    ): DefaultNetworkGateway {
        val clock =
            object : MonotonicClock {
                override val sleepWakeGeneration: StateFlow<Long> = MutableStateFlow(0L)

                override fun nowMs(): Long = System.nanoTime() / 1_000_000L

                override fun wallNowMs(): Long = System.currentTimeMillis()
            }
        val credentials = CredentialGenerationTracker(FakeTokenStore("gho_tok"), FakeHostTokenRepository())
        return DefaultNetworkGateway(
            cooldownSource = DefaultEgressCooldownSource(FakeRateLimitRepository(), credentials, clock),
            monotonicClock = clock,
            reporter = reporter,
            scope = scope,
            initialConfig = config,
        )
    }

    private suspend fun checkThrough(
        gateway: NetworkGateway,
        packageName: String,
    ): TaskOutcome<UpdateCheckResult> {
        val egress =
            NetworkEgress(
                host = "api.github.com",
                credentialGroup = "github-core:test",
                trafficClass = NetworkTrafficClass.Metadata,
                source = NetworkSource.UpdateCheck,
            )
        val context = NetworkAttemptContext(operationId = packageName, owner = "tests", demand = TaskDemand.ForegroundNeeded)
        return when (gateway.withLease(egress, context) {}) {
            is NetworkGateway.LeaseOutcome.Executed -> completedResult()
            is NetworkGateway.LeaseOutcome.Refused -> TaskOutcome.Failed(TaskFailure(FailureCode.ResourceStuck))
        }
    }

    private class UnfinishedHandle : TaskHandle<UpdateCheckResult> {
        override val stage: StateFlow<TaskStage> = MutableStateFlow(TaskStage.Running(0, 1))

        override suspend fun await(): TaskOutcome<UpdateCheckResult> = awaitCancellation()

        override fun detachWait() = Unit
    }

    private class ControllableHandle : TaskHandle<UpdateCheckResult> {
        val awaitEntered = CompletableDeferred<Unit>()
        private val outcome = CompletableDeferred<TaskOutcome<UpdateCheckResult>>()
        override val stage: StateFlow<TaskStage> = MutableStateFlow(TaskStage.Running(0, 1))

        fun complete(result: TaskOutcome<UpdateCheckResult>) {
            outcome.complete(result)
        }

        override suspend fun await(): TaskOutcome<UpdateCheckResult> {
            awaitEntered.complete(Unit)
            return outcome.await()
        }

        override fun detachWait() = Unit
    }

    private fun completedResult(): TaskOutcome.Completed<UpdateCheckResult> =
        TaskOutcome.Completed(
            UpdateCheckResult(
                availability = UpdateAvailability.UpToDate,
                reason = UpdateReason.UP_TO_DATE,
            ),
        )
}
