package zed.rainxch.core.domain.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DialogProbeVsWriteCancellationTest {
    @Test
    fun internalCancellationWhileTheRunnerIsActiveIsReportedAsFailed() =
        runBlocking {
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val runner = WriteSubmissionRunner(scope = appScope, timeoutMs = 5_000L)
                val outcomeDeferred = CompletableDeferred<WriteOutcome<String>>()
                runner.submit(
                    key = "write:internal-cancel",
                    block = { throw CancellationException("provider client closed") },
                    onOutcome = { outcomeDeferred.complete(it) },
                )

                val outcome = withTimeout(5_000L) { outcomeDeferred.await() }
                val failed = assertIs<WriteOutcome.Failed>(outcome)
                assertIs<CancellationException>(failed.error)
                assertFalse(runner.isInFlight("write:internal-cancel"))

                val resultCancellation =
                    runner.execute<String>("write:result-cancel") {
                        Result.failure(CancellationException("client already cancelled"))
                    }
                assertIs<WriteOutcome.Failed>(resultCancellation)
                assertFalse(runner.isInFlight("write:result-cancel"))
            } finally {
                appScope.cancel()
            }
        }

    @Test
    fun externalCancellationOfTheRunnerJobStillCancelsAndSkipsTheOutcome() =
        runBlocking {
            val runnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val runner = WriteSubmissionRunner(scope = runnerScope, timeoutMs = 5_000L)
                val started = CompletableDeferred<Unit>()
                val outcomeCalls = AtomicInteger(0)
                val job =
                    assertNotNull(
                        runner.submit<String>(
                            key = "write:external-cancel",
                            block = {
                                started.complete(Unit)
                                awaitCancellation()
                            },
                            onOutcome = { outcomeCalls.incrementAndGet() },
                        ),
                    )
                withTimeout(5_000L) { started.await() }

                job.cancelAndJoin()

                assertTrue(job.isCancelled)
                assertEquals(0, outcomeCalls.get(), "external cancellation must not fabricate an outcome")
                assertFalse(runner.isInFlight("write:external-cancel"))
            } finally {
                runnerScope.cancel()
            }
        }

    @Test
    fun writeSubmissionSurvivesCallerScopeCancellationWithZeroRetriesAndSingleFlight() =
        runBlocking {
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                assertEquals(15_000L, DEFAULT_WRITE_SUBMISSION_TIMEOUT_MS)
                val runner = WriteSubmissionRunner(scope = appScope, timeoutMs = 5_000L)
                val attempts = AtomicInteger(0)
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val outcomeDeferred = CompletableDeferred<WriteOutcome<String>>()

                dialogScope.launch {
                    runner.submit(
                        key = "write:issue:1",
                        block = {
                            attempts.incrementAndGet()
                            started.complete(Unit)
                            release.await()
                            Result.success("created")
                        },
                        onOutcome = { outcomeDeferred.complete(it) },
                    )
                }

                withTimeout(5_000L) { started.await() }
                assertTrue(runner.isInFlight("write:issue:1"))

                val duplicateOutcome = CompletableDeferred<WriteOutcome<String>>()
                runner.submit(
                    key = "write:issue:1",
                    block = {
                        attempts.incrementAndGet()
                        Result.success("duplicate")
                    },
                    onOutcome = { duplicateOutcome.complete(it) },
                )
                assertEquals(WriteOutcome.AlreadyInFlight, withTimeout(5_000L) { duplicateOutcome.await() })
                assertEquals(1, attempts.get())

                // Dismissing the modal cancels the caller scope, but the committed write keeps running.
                dialogScope.cancel()
                release.complete(Unit)

                val finalOutcome = withTimeout(5_000L) { outcomeDeferred.await() }
                val succeeded = assertIs<WriteOutcome.Succeeded<String>>(finalOutcome)
                assertEquals("created", succeeded.value)
                assertEquals(1, attempts.get())
                assertFalse(runner.isInFlight("write:issue:1"))
            } finally {
                dialogScope.cancel()
                appScope.cancel()
            }
        }

    @Test
    fun writeSubmissionEnforcesHardTimeoutAndZeroRetriesOnFailure() =
        runBlocking {
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val runner = WriteSubmissionRunner(scope = appScope, timeoutMs = 80L)
                val timeoutAttempts = AtomicInteger(0)
                val timedOut =
                    runner.execute(key = "write:timeout") {
                        timeoutAttempts.incrementAndGet()
                        delay(5_000L)
                        Result.success("late")
                    }
                val timeoutResult = assertIs<WriteOutcome.TimedOut>(timedOut)
                assertEquals(80L, timeoutResult.timeoutMs)
                assertEquals(1, timeoutAttempts.get())
                assertFalse(runner.isInFlight("write:timeout"))

                val failAttempts = AtomicInteger(0)
                val failed =
                    runner.execute<String>(key = "write:fail") {
                        failAttempts.incrementAndGet()
                        Result.failure(IllegalStateException("server 500"))
                    }
                assertIs<WriteOutcome.Failed>(failed)
                assertEquals(1, failAttempts.get())
                assertFalse(runner.isInFlight("write:fail"))
            } finally {
                appScope.cancel()
            }
        }
}
