package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskHandle
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.TaskStage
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
                            registerChild = { UnfinishedHandle() },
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
                        registerChild = { UnfinishedHandle() },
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

    private class UnfinishedHandle : TaskHandle<UpdateCheckResult> {
        override val stage: StateFlow<TaskStage> = MutableStateFlow(TaskStage.Running(0, 1))

        override suspend fun await(): TaskOutcome<UpdateCheckResult> = awaitCancellation()

        override fun detachWait() = Unit
    }
}
