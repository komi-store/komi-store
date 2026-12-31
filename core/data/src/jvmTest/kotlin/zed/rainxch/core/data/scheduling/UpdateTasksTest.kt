package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.network.BackgroundRequest
import zed.rainxch.core.data.repository.NoopLogger
import zed.rainxch.core.data.scheduling.UpdateOperationModels.CheckAllOperation
import zed.rainxch.core.domain.diagnostics.DiagnosticEvent
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.NetworkAdmissionOutcome
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.TaskStage
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import zed.rainxch.core.domain.scheduling.UpdateSummary
import zed.rainxch.core.domain.scheduling.UpdateTaskOutcomeEvent
import zed.rainxch.core.domain.scheduling.UpdateTaskStopEvent
import zed.rainxch.core.domain.scheduling.UserRetry
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LargeClass", "LongMethod")
class UpdateTasksTest {
    @Test
    fun two_callers_for_the_same_package_share_one_execution() =
        withTasks { scope ->
            val release = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker { req ->
                    release.await()
                    completed()
                }
            val tasks = newTasks(scope, checker, listOf(PackageTarget(PKG_A)))

            val first = tasks.checkWindow(PKG_A)
            val second = tasks.checkWindow(PKG_A)
            release.complete(Unit)

            assertTrue(first.await() is TaskOutcome.Completed)
            assertTrue(second.await() is TaskOutcome.Completed)
            assertEquals(listOf(PKG_A), checker.calls)
        }

    @Test
    fun cancelling_one_waiter_keeps_the_shared_run_alive() =
        withTasks { scope ->
            val release = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker { req ->
                    release.await()
                    completed()
                }
            val tasks = newTasks(scope, checker, listOf(PackageTarget(PKG_A)))

            val first = tasks.checkWindow(PKG_A)
            val second = tasks.checkWindow(PKG_A)
            val firstWait = scope.launch { first.await() }
            delay(40)
            firstWait.cancelAndJoin()

            release.complete(Unit)

            assertTrue(second.await() is TaskOutcome.Completed)
            assertEquals(listOf(PKG_A), checker.calls)
        }

    @Test
    fun foreground_join_escalates_live_demand_and_reevaluates_gateway_waiters() =
        withTasks { scope ->
            val gateway = SignalRecordingGateway(newGateway(scope))
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val captured = CompletableDeferred<WindowCheckRequest>()
            val checker =
                RecordingChecker { req ->
                    captured.complete(req)
                    started.complete(Unit)
                    release.await()
                    completed()
                }
            val tasks = newTasks(scope, checker, listOf(PackageTarget(PKG_A)), gateway = gateway)

            val base = tasks.checkWindow(PKG_A, TaskDemand.NormalProgress, userInitiated = false)
            started.await()
            val request = captured.await()
            assertEquals(TaskDemand.NormalProgress, request.demand)
            assertFalse(request.userInitiated)
            assertEquals(TaskDemand.NormalProgress, request.demandProvider?.invoke())
            assertFalse(request.userInitiatedProvider?.invoke() == true)
            val reevaluatesAfterStart = gateway.reevaluateCalls.get()

            val foreground = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded, userInitiated = true)
            assertEquals(TaskDemand.NormalProgress, request.demand, "the running request keeps its launch snapshot")
            assertFalse(request.userInitiated, "the running request keeps its launch snapshot")
            assertEquals(TaskDemand.ForegroundNeeded, request.demandProvider?.invoke())
            assertTrue(request.userInitiatedProvider?.invoke() == true)
            assertTrue(
                gateway.reevaluateCalls.get() > reevaluatesAfterStart,
                "a foreground join must ask the gateway to re-evaluate queued waiters",
            )

            release.complete(Unit)
            assertIs<TaskOutcome.Completed<*>>(withTimeout(1_000L) { base.await() })
            assertIs<TaskOutcome.Completed<*>>(withTimeout(1_000L) { foreground.await() })
            assertEquals(listOf(PKG_A), checker.calls, "Join must not start a second checker")
        }

    @Test
    fun detaching_foreground_join_restores_live_demand_without_restarting_execution() =
        withTasks { scope ->
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val captured = CompletableDeferred<WindowCheckRequest>()
            val checker =
                RecordingChecker { req ->
                    captured.complete(req)
                    started.complete(Unit)
                    release.await()
                    completed()
                }
            val tasks = newTasks(scope, checker, listOf(PackageTarget(PKG_A)))

            val base = tasks.checkWindow(PKG_A, TaskDemand.NormalProgress, userInitiated = false)
            started.await()
            val request = captured.await()
            val foregroundJoin = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded, userInitiated = true)
            assertEquals(TaskDemand.ForegroundNeeded, request.demandProvider?.invoke())
            assertTrue(request.userInitiatedProvider?.invoke() == true)

            foregroundJoin.detachWait()
            assertEquals(TaskDemand.NormalProgress, request.demandProvider?.invoke())
            assertFalse(request.userInitiatedProvider.invoke())
            assertFalse(base.stage.value is TaskStage.Terminal)

            release.complete(Unit)
            assertIs<TaskOutcome.Completed<*>>(withTimeout(1_000L) { base.await() })
            assertEquals(listOf(PKG_A), checker.calls, "detaching a joiner must not restart the shared run")
        }

    @Test
    fun background_demand_preserves_background_request_context_and_foreground_join_deactivates_it() =
        withTasks { scope ->
            val seenBackground = mutableMapOf<String, Boolean>()
            val markerActiveAtStart = CompletableDeferred<Boolean>()
            val markerActiveAfterEscalation = CompletableDeferred<Boolean>()
            val aStarted = CompletableDeferred<Unit>()
            val releaseA = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker { req ->
                    val marker = currentCoroutineContext()[BackgroundRequest]
                    seenBackground[req.packageName] = marker?.isActive?.invoke() == true
                    if (req.packageName == PKG_A) {
                        aStarted.complete(Unit)
                        markerActiveAtStart.complete(marker?.isActive?.invoke() == true)
                        releaseA.await()
                        markerActiveAfterEscalation.complete(marker?.isActive?.invoke() == true)
                    }
                    completed()
                }
            val tasks = newTasks(scope, checker, listOf(PackageTarget(PKG_A), PackageTarget(PKG_B)))

            val a = tasks.checkWindow(PKG_A, TaskDemand.NormalProgress)
            aStarted.await()
            assertTrue(markerActiveAtStart.await())
            val foregroundJoin = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded, userInitiated = true)
            releaseA.complete(Unit)
            assertIs<TaskOutcome.Completed<*>>(withTimeout(1_000L) { a.await() })
            assertIs<TaskOutcome.Completed<*>>(withTimeout(1_000L) { foregroundJoin.await() })
            assertFalse(
                markerActiveAfterEscalation.await(),
                "a live foreground join must deactivate the dynamic background marker",
            )

            tasks.checkWindow(PKG_B, TaskDemand.ForegroundNeeded).await()

            assertEquals(true, seenBackground[PKG_A])
            assertEquals(false, seenBackground[PKG_B])
        }

    @Test
    fun window_stage_stays_queued_at_launch_and_follows_checker_wait_and_granted_callbacks() =
        withTasks { scope ->
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val captured = CompletableDeferred<WindowCheckRequest>()
            val checker =
                RecordingChecker { req ->
                    captured.complete(req)
                    started.complete(Unit)
                    release.await()
                    completed()
                }
            val tasks = newTasks(scope, checker, listOf(PackageTarget(PKG_A)))

            val handle = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded)
            started.await()
            val request = captured.await()

            // Launch must not fabricate Running: the stage stays Queued until the checker reports a grant.
            assertEquals(TaskStage.Queued(TaskWaitReason.WaitingSlot), handle.stage.value)

            request.onWait(TaskWaitReason.WaitingCooldown)
            assertEquals(TaskStage.Queued(TaskWaitReason.WaitingCooldown), handle.stage.value)

            request.onGranted()
            assertEquals(TaskStage.Running(completedCount = 0, totalCount = 1), handle.stage.value)

            request.onWait(TaskWaitReason.RetryingHop)
            assertEquals(TaskStage.Queued(TaskWaitReason.RetryingHop), handle.stage.value)

            request.onGranted()
            assertEquals(TaskStage.Running(completedCount = 0, totalCount = 1), handle.stage.value)

            release.complete(Unit)
            assertIs<TaskOutcome.Completed<*>>(withTimeout(1_000L) { handle.await() })
            assertEquals(TaskStage.Terminal, handle.stage.value)

            // A late grant from a finished operation must not resurrect a non-terminal stage.
            request.onGranted()
            assertEquals(TaskStage.Terminal, handle.stage.value)
        }

    @Test
    fun window_granted_callback_does_not_override_stopping_after_stop_requested() =
        withTasks { scope ->
            val started = CompletableDeferred<Unit>()
            val afterCancel = CompletableDeferred<Unit>()
            val grantedAfterStop = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker { req ->
                    started.complete(Unit)
                    withContext(NonCancellable) {
                        afterCancel.await()
                        req.onGranted()
                        grantedAfterStop.complete(Unit)
                        release.await()
                    }
                    completed()
                }
            val tasks = newTasks(scope, checker, listOf(PackageTarget(PKG_A)))

            val handle = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded)
            started.await()
            tasks.cancelWindow(PKG_A)
            assertEquals(TaskStage.Stopping, handle.stage.value)

            afterCancel.complete(Unit)
            grantedAfterStop.await()
            assertEquals(
                TaskStage.Stopping,
                handle.stage.value,
                "a granted callback racing with stop must not overwrite Stopping with Running",
            )

            release.complete(Unit)
            assertIs<TaskOutcome.Cancelled>(withTimeout(1_000L) { handle.await() })
            assertEquals(TaskStage.Terminal, handle.stage.value)
        }

    @Test
    fun cancelling_pending_replacement_executes_zero_times() =
        withTasks { scope ->
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker {
                    started.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    completed()
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A)),
                    pendingReplacementTimeoutMs = 30_000L,
                )

            val original = tasks.checkWindow(PKG_A, TaskDemand.NormalProgress)
            started.await()
            tasks.cancelWindow(PKG_A)

            // The same-key caller queues as pending behind the stopping op and is cancelled before it ever runs.
            val replacement = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded)
            tasks.cancelWindow(PKG_A)
            assertIs<TaskOutcome.Cancelled>(withTimeout(1_000L) { replacement.await() })
            assertEquals(listOf(PKG_A), checker.calls)

            release.complete(Unit)
            assertIs<TaskOutcome.Cancelled>(withTimeout(1_000L) { original.await() })
            assertEquals(listOf(PKG_A), checker.calls)
        }

    @Test
    fun rapid_submit_and_cancel_never_hangs() =
        withTasks { scope ->
            val checker = RecordingChecker { completed() }
            val tasks = newTasks(scope, checker, listOf(PackageTarget(PKG_A)))

            // Rapid submit + immediate cancel loop proves no cancellation before start can hang.
            repeat(20) { idx ->
                val pkg = "rapid.$idx"
                val handle = tasks.checkWindow(pkg, TaskDemand.NormalProgress)
                tasks.cancelWindow(pkg)
                val outcome = withTimeout(1_000L) { handle.await() }
                assertTrue(outcome is TaskOutcome.Cancelled || outcome is TaskOutcome.Completed)
            }
        }

    @Test
    fun stop_timeout_reports_warn_keeps_stopping_and_pending_replacement_times_out_as_resource_stuck() =
        withTasks { scope ->
            val reporter = RecordingDiagnosticReporter()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker {
                    started.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    completed()
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A)),
                    stopTimeoutMs = 40L,
                    pendingReplacementTimeoutMs = 80L,
                    reporter = reporter,
                )

            val stuckHandle = tasks.checkWindow(PKG_A)
            started.await()
            tasks.cancelWindow(PKG_A)
            delay(200)

            // Stop confirmation is diagnostic-only: the op must stay Stopping (never fabricate Terminal).
            assertEquals(TaskStage.Stopping, stuckHandle.stage.value)
            val stopTimeout =
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .single { it.fallbackKind == "StopTimedOut" }
            assertEquals(DiagnosticSeverity.WARN, stopTimeout.severity)
            assertNull(stopTimeout.host)
            assertEquals("update-task-stop", stopTimeout.stage)
            assertEquals("taskStopUnconfirmed", stopTimeout.detailCode)
            val stopRequested =
                reporter.events
                    .filterIsInstance<UpdateTaskStopEvent>()
                    .first { it.outcome == "stopRequested" }
            assertEquals("stopping", stopRequested.stage)
            assertTrue(
                reporter.events
                    .filterIsInstance<UpdateTaskStopEvent>()
                    .any { it.outcome == "stopWaitTimedOut" && it.severity == DiagnosticSeverity.WARN && it.waitMs == 40L },
            )
            assertTrue(
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .none { it.fallbackKind == "ZombieResourceStuck" },
                "no replacement has been queued yet",
            )

            // A same-key request waits in pending for pendingReplacementTimeoutMs, then reports ResourceStuck.
            val replacement = tasks.checkWindow(PKG_A)
            val failed = assertIs<TaskOutcome.Failed>(withTimeout(2_000L) { replacement.await() })
            assertEquals(FailureCode.ResourceStuck, failed.error.code)
            assertEquals("zombieStuck", failed.error.detail)
            val zombieStuck =
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .single { it.fallbackKind == "ZombieResourceStuck" }
            assertEquals(DiagnosticSeverity.WARN, zombieStuck.severity)
            assertEquals(FailureCode.ResourceStuck.wireName, zombieStuck.detailCode)
            assertEquals("80", zombieStuck.extraData["timeoutMs"])
            assertEquals(listOf(PKG_A), checker.calls, "the stuck replacement must never enter the checker")

            // When the uncooperative task eventually finishes, it settles Cancelled cleanly.
            release.complete(Unit)
            assertIs<TaskOutcome.Cancelled>(withTimeout(1_000L) { stuckHandle.await() })
            assertEquals(listOf(PKG_A), checker.calls)
        }

    @Test
    fun window_waits_in_real_gateway_queue_without_task_requeue_or_slow_heartbeat() =
        withTasks { scope ->
            val reporter = RecordingDiagnosticReporter()
            val gateway: NetworkGateway =
                newGateway(
                    scope = scope,
                    clock = FakeMonotonicClock(initialMonotonicMs = 1_000L),
                    reporter = reporter,
                    config = singleSlotConfig(),
                )
            val aHolding = CompletableDeferred<Unit>()
            val bEntered = CompletableDeferred<Unit>()
            val bDone = CompletableDeferred<Unit>()
            val releaseA = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker { req ->
                    val context = requestContext(req)
                    when (req.packageName) {
                        PKG_A -> {
                            executedOutcome(
                                gateway.withLease(hostEgress(), context) {
                                    aHolding.complete(Unit)
                                    releaseA.await()
                                    completed()
                                },
                            )
                        }

                        else -> {
                            bEntered.complete(Unit)
                            executedOutcome(
                                gateway.withLease(hostEgress(), context) {
                                    bDone.complete(Unit)
                                    completed()
                                },
                            )
                        }
                    }
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A), PackageTarget(PKG_B)),
                    inFlightCap = 1,
                    reporter = reporter,
                    gateway = gateway,
                )

            val a = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded)
            aHolding.await()
            val b = tasks.checkWindow(PKG_B, TaskDemand.ForegroundNeeded)
            bEntered.await()
            withTimeout(1_000L) {
                while (!hasGatewayWaitSignal(reporter)) delay(5)
            }
            assertFalse(bDone.isCompleted, "B must wait inside the gateway queue")

            // Both checkers are active under inFlightCap=1: waiting happens in the gateway, not the task layer.
            assertEquals(2, checker.maxRunning)
            assertEquals(listOf(PKG_A, PKG_B), checker.calls)

            releaseA.complete(Unit)
            assertIs<TaskOutcome.Completed<*>>(withTimeout(1_000L) { a.await() })
            assertIs<TaskOutcome.Completed<*>>(withTimeout(1_000L) { b.await() })
            assertEquals(listOf(PKG_A, PKG_B), checker.calls, "gateway queueing must not re-run the checker")
            assertTrue(
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .none { it.fallbackKind == "MissedWakeupRecovered" },
                "no task-layer slow heartbeat / missed-wakeup fallback may fire: ${reporter.events}",
            )
        }

    @Test
    fun check_all_cancel_detaches_shared_single_package_immediately_without_waiting_for_it() =
        withTasks { scope ->
            val sharedStarted = CompletableDeferred<Unit>()
            val sharedRelease = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker { req ->
                    if (req.packageName == PKG_A) {
                        sharedStarted.complete(Unit)
                        sharedRelease.await()
                    }
                    completed()
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A), PackageTarget(PKG_B)),
                )

            // Details screen starts a standalone check on PKG_A that stays blocked.
            val detailsHandle = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded)
            sharedStarted.await()

            // Library starts checkAll which joins PKG_A.
            val checkAllHandle = tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true)
            delay(40)

            // Cancel checkAll while PKG_A is STILL blocked: checkAll MUST immediately settle Cancelled!
            tasks.cancelAll()
            val allOutcome = withTimeout(500L) { checkAllHandle.await() }
            assertIs<TaskOutcome.Cancelled>(allOutcome)

            // Details' shared check on PKG_A MUST still be alive and complete once released!
            assertFalse(detailsHandle.stage.value is TaskStage.Terminal)
            sharedRelease.complete(Unit)
            assertIs<TaskOutcome.Completed<*>>(withTimeout(1_000L) { detailsHandle.await() })
            assertEquals(1, checker.calls.count { it == PKG_A })
        }

    @Test
    fun check_all_join_reconciles_mid_flight_added_packages_without_duplicates_and_never_stacks_second_round() =
        withTasks { scope ->
            val currentPackages = mutableListOf(PackageTarget(PKG_A))
            val firstStarted = CompletableDeferred<Unit>()
            val firstRelease = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker { req ->
                    if (req.packageName == PKG_A) {
                        firstStarted.complete(Unit)
                        firstRelease.await()
                    }
                    completed()
                }
            val tasks =
                UpdateTasksImpl(
                    scope = scope,
                    checker = checker,
                    enabledPackages = { synchronized(currentPackages) { currentPackages.toList() } },
                    logger = NoopLogger,
                    monotonicClock = FakeMonotonicClock(),
                )

            val firstRun = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)
            firstStarted.await()

            // New package installed mid-flight; second caller Joins checkAll -> delta PKG_B is reconciled!
            synchronized(currentPackages) { currentPackages += PackageTarget(PKG_B) }
            val joinedRun = tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true)
            delay(40)
            firstRelease.complete(Unit)

            val summary1 = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(2_000L) { firstRun.await() }).value
            val summary2 = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(2_000L) { joinedRun.await() }).value
            assertEquals(summary1, summary2)
            assertEquals(setOf(PKG_A, PKG_B), summary1.results.map { it.packageName }.toSet())
            assertEquals(1, checker.calls.count { it == PKG_A })
            assertEquals(1, checker.calls.count { it == PKG_B })
        }

    @Test
    fun check_all_cooldowns_start_strictly_after_terminal_and_reset_soft_state_clears_them() =
        withTasks { scope ->
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val reporter = RecordingDiagnosticReporter()
            var failAll = false
            val checker =
                RecordingChecker { req ->
                    // Simulate slow scan advancing the clock while running.
                    clock.advanceMs(10_000L)
                    if (failAll) {
                        WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))
                    } else {
                        completed()
                    }
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A)),
                    clock = clock,
                    reporter = reporter,
                )

            // Manual run starts at t=1_000 and ends at t=11_000 -> manual 4s cooldown ends at t=15_000.
            assertIs<TaskOutcome.Completed<*>>(tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true).await())
            clock.advanceMs(2_000L) // t=13_000 < 15_000
            val manualBlocked =
                assertIs<TaskOutcome.Failed>(
                    tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true).await(),
                )
            assertEquals(FailureCode.CooldownActive, manualBlocked.error.code)
            assertEquals(2_000L, manualBlocked.error.retryAfterMs)
            val rejection =
                reporter.events
                    .filterIsInstance<UpdateTaskOutcomeEvent>()
                    .last { it.taskKey == "update-check-all" && it.failureCode == FailureCode.CooldownActive.wireName }
            assertEquals("foregroundneeded", rejection.demand)
            assertTrue(rejection.userInitiated)
            assertTrue(rejection.operationId.isNotBlank())

            // Past 4s -> allowed; now fail all to trigger 3m automatic failure backoff!
            clock.advanceMs(2_000L) // t=15_000
            failAll = true
            val failedSummary =
                assertIs<TaskOutcome.Completed<UpdateSummary>>(
                    tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false).await(),
                ).value
            assertEquals(0, failedSummary.completed)
            assertEquals(1, failedSummary.failed)

            // Auto check within 3m (180_000ms) is blocked.
            clock.advanceMs(60_000L)
            val autoBlocked =
                assertIs<TaskOutcome.Failed>(
                    tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false).await(),
                )
            assertEquals(FailureCode.CooldownActive, autoBlocked.error.code)

            // resetSoftState clears cooldowns immediately.
            tasks.resetSoftState()
            failAll = false
            val afterReset = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false).await()
            assertIs<TaskOutcome.Completed<*>>(afterReset)
        }

    @Test
    fun zero_progress_watchdog_reports_warn_and_terminates_stalled_check_all() =
        withTasks { scope ->
            val reporter = RecordingDiagnosticReporter()
            val checker = RecordingChecker { awaitCancellation() }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A)),
                    zeroProgressTimeoutMs = 80L,
                    reporter = reporter,
                )

            val outcome = withTimeout(2_000L) { tasks.checkAll().await() }
            val failed = assertIs<TaskOutcome.Failed>(outcome)
            assertEquals(FailureCode.ResourceStuck, failed.error.code)
            assertTrue(
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .any { it.fallbackKind == "ZeroProgressWatchdog" && it.severity == DiagnosticSeverity.WARN },
            )
        }

    @Test
    fun check_all_propagates_parent_operation_id_to_child_windows_and_events() =
        withTasks { scope ->
            val reporter = RecordingDiagnosticReporter()
            val seenParents = Collections.synchronizedMap(mutableMapOf<String, String?>())
            val checker =
                RecordingChecker { req ->
                    seenParents[req.packageName] = req.parentOperationId
                    completed()
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A), PackageTarget(PKG_B)),
                    reporter = reporter,
                )

            assertIs<TaskOutcome.Completed<*>>(tasks.checkAll().await())

            val checkAllEvent =
                reporter.events
                    .filterIsInstance<UpdateTaskOutcomeEvent>()
                    .single { it.taskKey == "update-check-all" }
            assertNull(checkAllEvent.parentOperationId)
            val windowEvents =
                reporter.events
                    .filterIsInstance<UpdateTaskOutcomeEvent>()
                    .filter { it.taskKey.startsWith("update-window:") }
            assertEquals(2, windowEvents.size)
            for (event in windowEvents) {
                assertEquals(checkAllEvent.operationId, event.parentOperationId)
            }
            assertEquals(checkAllEvent.operationId, seenParents[PKG_A])
            assertEquals(checkAllEvent.operationId, seenParents[PKG_B])
            assertNotNull(checkAllEvent.operationId)
        }

    @Test
    fun stopping_exit_race_promotes_pending_atomically_so_third_caller_joins_without_duplicate_run() =
        withTasks { scope ->
            val firstStarted = CompletableDeferred<Unit>()
            val allowFirstExit = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val allowSecondFinish = CompletableDeferred<Unit>()
            val attemptCounter = AtomicInteger(0)

            val checker =
                RecordingChecker {
                    when (attemptCounter.incrementAndGet()) {
                        1 -> {
                            firstStarted.complete(Unit)
                            withContext(NonCancellable) { allowFirstExit.await() }
                            completed()
                        }

                        else -> {
                            secondStarted.complete(Unit)
                            allowSecondFinish.await()
                            completed(updateAvailable = true)
                        }
                    }
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A)),
                    stopTimeoutMs = 40L,
                )

            val first = tasks.checkWindow(PKG_A, TaskDemand.NormalProgress)
            firstStarted.await()
            tasks.cancelWindow(PKG_A)
            delay(20)

            // Replacement queues behind stopping op1 and waits up to the default 8s replacement timeout.
            val second = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded)
            delay(20)

            // Release op1 and immediately race a 3rd caller on the same key: must Join replacement, never double-run.
            allowFirstExit.complete(Unit)
            val third = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded)

            withTimeout(1_000L) { secondStarted.await() }
            delay(40)
            allowSecondFinish.complete(Unit)

            val secondOut = assertIs<TaskOutcome.Completed<UpdateCheckResult>>(withTimeout(1_000L) { second.await() })
            val thirdOut = assertIs<TaskOutcome.Completed<UpdateCheckResult>>(withTimeout(1_000L) { third.await() })
            assertIs<TaskOutcome.Cancelled>(withTimeout(1_000L) { first.await() })
            assertEquals(secondOut.value, thirdOut.value)
            assertEquals(1, checker.maxRunning)
            assertEquals(2, checker.calls.count { it == PKG_A })
        }

    @Test
    fun stop_timeout_reports_diagnostics_without_gateway_zombie_signal() =
        withTasks { scope ->
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val reporter = RecordingDiagnosticReporter()
            val realGateway = newGateway(scope, clock, reporter)
            val gateway = SignalRecordingGateway(realGateway)

            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker {
                    started.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    completed()
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A, sourceHost = "codeberg.org")),
                    stopTimeoutMs = 50L,
                    clock = clock,
                    reporter = reporter,
                    gateway = gateway,
                )

            val handle = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded)
            started.await()
            tasks.cancelWindow(PKG_A)
            delay(200)

            // Stop timeout is diagnostic-only: the task layer no longer attributes a host or reports ZombieChanged.
            assertEquals(TaskStage.Stopping, handle.stage.value)
            val stopTimeout =
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .single { it.fallbackKind == "StopTimedOut" }
            assertEquals(DiagnosticSeverity.WARN, stopTimeout.severity)
            assertNull(stopTimeout.host)
            assertEquals("update-task-stop", stopTimeout.stage)
            assertEquals("taskStopUnconfirmed", stopTimeout.detailCode)
            assertTrue(
                gateway.signals.isEmpty(),
                "stop timeout must not report gateway zombie signals: ${gateway.signals}",
            )
            assertEquals(0, realGateway.channelSnapshot("codeberg.org").activeZombies)
            assertTrue(gateway.reevaluateCalls.get() > 0)

            release.complete(Unit)
            assertIs<TaskOutcome.Cancelled>(withTimeout(2_000L) { handle.await() })
            assertEquals(0, realGateway.channelSnapshot("codeberg.org").activeZombies)
            assertTrue(
                gateway.signals.isEmpty(),
                "late release must not report gateway zombie signals: ${gateway.signals}",
            )
        }

    @Test
    fun cancelled_before_run_window_reports_live_demand_and_user_initiated() =
        withTasks { scope ->
            val reporter = RecordingDiagnosticReporter()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker {
                    started.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    completed()
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A)),
                    pendingReplacementTimeoutMs = 30_000L,
                    reporter = reporter,
                )

            val original = tasks.checkWindow(PKG_A, TaskDemand.NormalProgress, userInitiated = false)
            started.await()
            tasks.cancelWindow(PKG_A)

            // The replacement is still pending (never launched); its live waiter demand must drive diagnostics.
            val replacement = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded, userInitiated = true)
            delay(20)
            tasks.cancelWindow(PKG_A)
            assertIs<TaskOutcome.Cancelled>(withTimeout(1_000L) { replacement.await() })

            val cancelledBeforeRun =
                reporter.events
                    .filterIsInstance<UpdateTaskOutcomeEvent>()
                    .single { it.taskKey == "update-window:$PKG_A" }
            assertEquals("cancelled", cancelledBeforeRun.outcome)
            assertEquals("foregroundneeded", cancelledBeforeRun.demand)
            assertTrue(cancelledBeforeRun.userInitiated)

            release.complete(Unit)
            assertIs<TaskOutcome.Cancelled>(withTimeout(1_000L) { original.await() })
            val outcomes =
                reporter.events
                    .filterIsInstance<UpdateTaskOutcomeEvent>()
                    .filter { it.taskKey == "update-window:$PKG_A" }
            assertEquals(2, outcomes.size)
            val ranOutcome = outcomes.single { it.operationId != cancelledBeforeRun.operationId }
            assertEquals("cancelled", ranOutcome.outcome)
            assertEquals("normalprogress", ranOutcome.demand)
            assertFalse(ranOutcome.userInitiated)
            assertEquals(listOf(PKG_A), checker.calls)
        }

    @Test
    fun pending_replacement_default_timeout_is_eight_seconds() {
        assertEquals(8_000L, UpdateTasksImpl.DEFAULT_PENDING_REPLACEMENT_TIMEOUT_MS)
    }

    @Test
    fun check_all_trailing_delta_package_is_protected_by_zero_progress_watchdog() =
        withTasks { scope ->
            val reporter = RecordingDiagnosticReporter()
            val currentPackages = mutableListOf(PackageTarget(PKG_A))
            val firstStarted = CompletableDeferred<Unit>()
            val allowFirstFinish = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker { req ->
                    if (req.packageName == PKG_A) {
                        firstStarted.complete(Unit)
                        allowFirstFinish.await()
                        completed()
                    } else {
                        awaitCancellation()
                    }
                }
            val tasks =
                UpdateTasksImpl(
                    scope = scope,
                    checker = checker,
                    enabledPackages = { synchronized(currentPackages) { currentPackages.toList() } },
                    logger = NoopLogger,
                    monotonicClock = FakeMonotonicClock(),
                    reporter = reporter,
                    inFlightCap = 1,
                    zeroProgressTimeoutMs = 80L,
                )

            val firstRun = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)
            firstStarted.await()
            synchronized(currentPackages) { currentPackages += PackageTarget(PKG_B) }
            val joinedRun = tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true)
            delay(20)
            // Release PKG_A so the trailing delta package PKG_B becomes the sole active tail under watchdog.
            allowFirstFinish.complete(Unit)

            val outcome = withTimeout(2_000L) { firstRun.await() }
            assertEquals(outcome, withTimeout(2_000L) { joinedRun.await() })
            val failed = assertIs<TaskOutcome.Failed>(outcome)
            assertEquals(FailureCode.ResourceStuck, failed.error.code)
            assertTrue(
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .any { it.fallbackKind == "ZeroProgressWatchdog" && it.severity == DiagnosticSeverity.WARN },
            )
        }

    @Test
    fun cancelling_check_window_while_reevaluate_blocks_detaches_waiter_and_cancels_checker() =
        withTasks { scope ->
            val entered = CompletableDeferred<Unit>()
            val neverReleased = CompletableDeferred<Unit>()
            val gateway = ReevaluateBlockingGateway(newGateway(scope), blockOnCall = 1, entered, neverReleased)
            val checkerEntered = CompletableDeferred<Unit>()
            val checkerCancelled = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker {
                    checkerEntered.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (e: CancellationException) {
                        checkerCancelled.complete(Unit)
                        throw e
                    }
                }
            val tasks = newTasks(scope, checker, listOf(PackageTarget(PKG_A)), gateway = gateway)

            val caller = scope.launch { tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded, userInitiated = true) }
            withTimeout(1_000L) { entered.await() }
            withTimeout(1_000L) { checkerEntered.await() }
            caller.cancelAndJoin()

            withTimeout(2_000L) { checkerCancelled.await() }
            assertEquals(listOf(PKG_A), checker.calls)
        }

    @Test
    fun cancelling_check_all_while_reevaluate_blocks_detaches_waiter_and_cancels_runner() =
        withTasks { scope ->
            val reevaluateEntered = CompletableDeferred<Unit>()
            val neverReleased = CompletableDeferred<Unit>()
            val gateway = ReevaluateBlockingGateway(newGateway(scope), blockOnCall = 1, reevaluateEntered, neverReleased)
            val enabledEntered = CompletableDeferred<Unit>()
            val runnerCancelled = CompletableDeferred<Unit>()
            val checker = RecordingChecker { completed() }
            val tasks =
                UpdateTasksImpl(
                    scope = scope,
                    checker = checker,
                    enabledPackages = {
                        enabledEntered.complete(Unit)
                        try {
                            awaitCancellation()
                        } catch (e: CancellationException) {
                            runnerCancelled.complete(Unit)
                            throw e
                        }
                    },
                    logger = NoopLogger,
                    monotonicClock = FakeMonotonicClock(),
                    gateway = gateway,
                )

            val caller = scope.launch { tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true) }
            withTimeout(1_000L) { reevaluateEntered.await() }
            withTimeout(1_000L) { enabledEntered.await() }
            caller.cancelAndJoin()

            withTimeout(2_000L) { runnerCancelled.await() }
            assertTrue(checker.calls.isEmpty(), "a detached check-all waiter must not leave a ghost runner")
        }

    @Test
    fun cancelling_check_all_while_register_child_reevaluate_blocks_detaches_child_and_cancels_window() =
        withTasks { scope ->
            val reevaluateEntered = CompletableDeferred<Unit>()
            val neverReleased = CompletableDeferred<Unit>()
            val gateway =
                ReevaluateBlockingGateway(
                    delegate = newGateway(scope),
                    blockOnCall = 2,
                    entered = reevaluateEntered,
                    release = neverReleased,
                )
            val enabledEntered = CompletableDeferred<Unit>()
            val enabledRelease = CompletableDeferred<Unit>()
            val checkerEntered = CompletableDeferred<Unit>()
            val checkerCancelled = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker {
                    checkerEntered.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (e: CancellationException) {
                        checkerCancelled.complete(Unit)
                        throw e
                    }
                }
            val tasks =
                UpdateTasksImpl(
                    scope = scope,
                    checker = checker,
                    enabledPackages = {
                        enabledEntered.complete(Unit)
                        enabledRelease.await()
                        listOf(PackageTarget(PKG_A))
                    },
                    logger = NoopLogger,
                    monotonicClock = FakeMonotonicClock(),
                    gateway = gateway,
                )

            val handle = tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true)
            withTimeout(1_000L) { enabledEntered.await() }
            enabledRelease.complete(Unit)
            withTimeout(1_000L) { checkerEntered.await() }
            withTimeout(1_000L) { reevaluateEntered.await() }
            tasks.cancelAll()

            assertIs<TaskOutcome.Cancelled>(withTimeout(2_000L) { handle.await() })
            withTimeout(2_000L) { checkerCancelled.await() }
            assertEquals(listOf(PKG_A), checker.calls)
        }

    @Test
    fun check_all_join_before_refresh_gate_closes_is_reconciled_in_the_same_round() =
        withTasks { scope ->
            val gateEntered = CompletableDeferred<Unit>()
            val gateRelease = CompletableDeferred<Unit>()
            var firstGate = true
            val packages = mutableListOf(PackageTarget(PKG_A))
            val checker = RecordingChecker { completed() }
            val tasks =
                UpdateTasksImpl(
                    scope = scope,
                    checker = checker,
                    enabledPackages = { synchronized(packages) { packages.toList() } },
                    logger = NoopLogger,
                    monotonicClock = FakeMonotonicClock(),
                ).apply {
                    checkAllRunner.beforeRefreshGateHook = {
                        if (firstGate) {
                            firstGate = false
                            gateEntered.complete(Unit)
                            gateRelease.await()
                        }
                    }
                }

            val firstRun = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)
            withTimeout(1_000L) { gateEntered.await() }
            synchronized(packages) { packages += PackageTarget(PKG_B) }
            val joinedRun = tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true)
            gateRelease.complete(Unit)

            val firstSummary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(2_000L) { firstRun.await() }).value
            val joinedSummary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(2_000L) { joinedRun.await() }).value
            assertEquals(firstSummary, joinedSummary)
            assertEquals(setOf(PKG_A, PKG_B), firstSummary.results.map { it.packageName }.toSet())
            assertEquals(1, checker.calls.count { it == PKG_A })
            assertEquals(1, checker.calls.count { it == PKG_B })
        }

    @Test
    fun check_all_join_after_refresh_gate_closes_waits_for_old_run_then_starts_a_fresh_round() =
        withTasks { scope ->
            val gateEntered = CompletableDeferred<Unit>()
            val gateRelease = CompletableDeferred<Unit>()
            var firstGate = true
            val packages = mutableListOf(PackageTarget(PKG_A))
            val checker = RecordingChecker { completed() }
            val tasks =
                UpdateTasksImpl(
                    scope = scope,
                    checker = checker,
                    enabledPackages = { synchronized(packages) { packages.toList() } },
                    logger = NoopLogger,
                    monotonicClock = FakeMonotonicClock(),
                ).apply {
                    checkAllRunner.afterRefreshGateClosedHook = {
                        if (firstGate) {
                            firstGate = false
                            gateEntered.complete(Unit)
                            gateRelease.await()
                        }
                    }
                }

            val firstRun = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)
            withTimeout(1_000L) { gateEntered.await() }
            synchronized(packages) { packages += PackageTarget(PKG_B) }
            val joinedRun =
                scope.async(start = CoroutineStart.UNDISPATCHED) {
                    tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true)
                }
            gateRelease.complete(Unit)

            val firstSummary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(2_000L) { firstRun.await() }).value
            assertEquals(setOf(PKG_A), firstSummary.results.map { it.packageName }.toSet())
            val joinedHandle = withTimeout(2_000L) { joinedRun.await() }
            val joinedSummary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(2_000L) { joinedHandle.await() }).value
            assertEquals(setOf(PKG_A, PKG_B), joinedSummary.results.map { it.packageName }.toSet())
            assertEquals(2, checker.calls.count { it == PKG_A })
            assertEquals(1, checker.calls.count { it == PKG_B })
        }

    @Test
    fun checker_self_cancellation_without_stop_request_settles_as_failed() =
        withTasks { scope ->
            val checker = RecordingChecker { throw CancellationException("checker self-cancel") }
            val tasks = newTasks(scope, checker, listOf(PackageTarget(PKG_A)))

            val outcome = withTimeout(2_000L) { tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded).await() }
            val failed = assertIs<TaskOutcome.Failed>(outcome)
            assertEquals(FailureCode.Unexpected, failed.error.code)
            assertEquals("CancellationException", failed.error.detail)
        }

    @Test
    fun checker_fatal_error_without_stop_request_is_settled_by_the_completion_fallback() =
        withTasks { scope ->
            val checker = RecordingChecker { throw AssertionError("checker fatal") }
            val tasks = newTasks(scope, checker, listOf(PackageTarget(PKG_A)))

            val outcome = withTimeout(2_000L) { tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded).await() }
            val failed = assertIs<TaskOutcome.Failed>(outcome)
            assertEquals(FailureCode.Unexpected, failed.error.code)
            assertEquals("AssertionError", failed.error.detail)
        }

    @Test
    fun check_all_stage_writer_ignores_running_after_stop_requested() {
        val operation = CheckAllOperation("stage-race")
        operation.stage.value = TaskStage.Stopping
        operation.stopRequested = true
        operation.updateStageIfActive(TaskStage.Running(completedCount = 0, totalCount = 1))
        assertEquals(TaskStage.Stopping, operation.stage.value)

        operation.stopRequested = false
        operation.updateStageIfActive(TaskStage.Running(completedCount = 1, totalCount = 2))
        assertEquals(TaskStage.Running(completedCount = 1, totalCount = 2), operation.stage.value)
    }

    @Test
    fun pending_replacement_without_waiters_is_not_promoted_when_the_stopping_window_finishes() =
        withTasks { scope ->
            val reporter = BlockingFirstCancelledWindowReporter("update-window:$PKG_A")
            val firstStarted = CompletableDeferred<Unit>()
            val firstRelease = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker {
                    firstStarted.complete(Unit)
                    withContext(NonCancellable) { firstRelease.await() }
                    completed()
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A)),
                    pendingReplacementTimeoutMs = 30_000L,
                    reporter = reporter,
                )

            val original = tasks.checkWindow(PKG_A, TaskDemand.NormalProgress)
            firstStarted.await()
            tasks.cancelWindow(PKG_A)
            val pending = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded, userInitiated = true)
            firstRelease.complete(Unit)

            withContext(Dispatchers.IO) { withTimeout(2_000L) { reporter.blocked.await() } }
            pending.detachWait()
            reporter.releaseBlocked.complete(Unit)

            assertIs<TaskOutcome.Cancelled>(withTimeout(2_000L) { pending.await() })
            assertIs<TaskOutcome.Cancelled>(withTimeout(2_000L) { original.await() })
            assertEquals(
                1,
                checker.calls.count { it == PKG_A },
                "a pending op whose last waiter detached must never launch a checker",
            )
        }

    @Test
    fun pending_cancelled_after_last_waiter_detach_keeps_request_demand_snapshot() =
        withTasks { scope ->
            val reporter = RecordingDiagnosticReporter()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker {
                    started.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    completed()
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A)),
                    pendingReplacementTimeoutMs = 30_000L,
                    reporter = reporter,
                )

            val original = tasks.checkWindow(PKG_A, TaskDemand.NormalProgress, userInitiated = false)
            started.await()
            tasks.cancelWindow(PKG_A)
            val pending = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded, userInitiated = true)
            pending.detachWait()
            assertIs<TaskOutcome.Cancelled>(withTimeout(2_000L) { pending.await() })

            val cancelledBeforeRun =
                reporter.events
                    .filterIsInstance<UpdateTaskOutcomeEvent>()
                    .single { it.taskKey == "update-window:$PKG_A" && it.outcome == "cancelled" }
            assertEquals("foregroundneeded", cancelledBeforeRun.demand)
            assertTrue(cancelledBeforeRun.userInitiated)

            release.complete(Unit)
            assertIs<TaskOutcome.Cancelled>(withTimeout(2_000L) { original.await() })
        }

    @Test
    fun check_all_snapshot_survives_last_waiter_detach() =
        withTasks { scope ->
            val reporter = RecordingDiagnosticReporter()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker {
                    started.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    completed()
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A)),
                    reporter = reporter,
                )

            val handle = tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true)
            started.await()
            handle.detachWait()
            assertIs<TaskOutcome.Cancelled>(withTimeout(2_000L) { handle.await() })

            val outcomeEvent =
                reporter.events
                    .filterIsInstance<UpdateTaskOutcomeEvent>()
                    .single { it.taskKey == "update-check-all" }
            assertEquals("cancelled", outcomeEvent.outcome)
            assertEquals("foregroundneeded", outcomeEvent.demand)
            assertTrue(outcomeEvent.userInitiated)

            release.complete(Unit)
        }

    @Test
    fun pending_replacement_joined_by_check_all_updates_parent_and_dynamic_demand() =
        withTasks { scope ->
            val reporter = RecordingDiagnosticReporter()
            val gateway = SignalRecordingGateway(newGateway(scope))
            val firstStarted = CompletableDeferred<Unit>()
            val firstRelease = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val secondRelease = CompletableDeferred<Unit>()
            val secondRequest = CompletableDeferred<WindowCheckRequest>()
            val attemptCounter = AtomicInteger(0)
            val checker =
                RecordingChecker { req ->
                    if (attemptCounter.incrementAndGet() == 1) {
                        firstStarted.complete(Unit)
                        withContext(NonCancellable) { firstRelease.await() }
                        completed()
                    } else {
                        secondRequest.complete(req)
                        secondStarted.complete(Unit)
                        secondRelease.await()
                        completed()
                    }
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A)),
                    pendingReplacementTimeoutMs = 30_000L,
                    reporter = reporter,
                    gateway = gateway,
                )

            val original = tasks.checkWindow(PKG_A, TaskDemand.NormalProgress, userInitiated = false)
            firstStarted.await()
            tasks.cancelWindow(PKG_A)
            val pending = tasks.checkWindow(PKG_A, TaskDemand.NormalProgress, userInitiated = false)

            val beforeCheckAll = gateway.reevaluateCalls.get()
            val checkAllHandle = tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true)
            withTimeout(2_000L) {
                while (gateway.reevaluateCalls.get() < beforeCheckAll + 2) delay(5L)
            }

            firstRelease.complete(Unit)
            withTimeout(2_000L) { secondStarted.await() }
            val request = secondRequest.await()
            assertEquals(TaskDemand.ForegroundNeeded, request.demand)
            assertTrue(request.userInitiated)
            assertEquals(TaskDemand.ForegroundNeeded, request.demandProvider?.invoke())
            assertTrue(request.userInitiatedProvider?.invoke() == true)

            secondRelease.complete(Unit)
            assertIs<TaskOutcome.Completed<UpdateCheckResult>>(
                withTimeout(2_000L) { pending.await() },
            )
            assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(2_000L) { checkAllHandle.await() })
            assertIs<TaskOutcome.Cancelled>(withTimeout(2_000L) { original.await() })

            val checkAllEvent =
                reporter.events
                    .filterIsInstance<UpdateTaskOutcomeEvent>()
                    .single { it.taskKey == "update-check-all" }
            val windowEvent =
                reporter.events
                    .filterIsInstance<UpdateTaskOutcomeEvent>()
                    .single { it.operationId == request.operationId }
            assertEquals(checkAllEvent.operationId, request.parentOperationId)
            assertEquals(checkAllEvent.operationId, windowEvent.parentOperationId)
            assertEquals("foregroundneeded", windowEvent.demand)
            assertTrue(windowEvent.userInitiated)
        }

    @Test
    fun foreground_window_installs_background_request_and_marker_activates_after_foreground_detach() =
        withTasks { scope ->
            val markerDeferred = CompletableDeferred<BackgroundRequest?>()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker {
                    markerDeferred.complete(currentCoroutineContext()[BackgroundRequest])
                    started.complete(Unit)
                    release.await()
                    completed()
                }
            val tasks = newTasks(scope, checker, listOf(PackageTarget(PKG_A)))

            val foreground = tasks.checkWindow(PKG_A, TaskDemand.ForegroundNeeded, userInitiated = true)
            started.await()
            val marker = assertNotNull(markerDeferred.await())
            assertFalse(marker.isActive(), "a foreground-started window must start with an inactive marker")
            val background = tasks.checkWindow(PKG_A, TaskDemand.NormalProgress, userInitiated = false)
            assertFalse(marker.isActive())
            foreground.detachWait()
            assertTrue(marker.isActive(), "detaching the foreground waiter must activate the dynamic marker")

            release.complete(Unit)
            assertIs<TaskOutcome.Completed<UpdateCheckResult>>(withTimeout(2_000L) { background.await() })
            assertEquals(listOf(PKG_A), checker.calls)
        }

    @Test
    fun check_all_with_empty_initial_packages_waits_for_the_refresh_gate_before_completing() =
        withTasks { scope ->
            val gateEntered = CompletableDeferred<Unit>()
            val gateRelease = CompletableDeferred<Unit>()
            var firstGate = true
            val packages = mutableListOf<PackageTarget>()
            val checker = RecordingChecker { completed() }
            val tasks =
                UpdateTasksImpl(
                    scope = scope,
                    checker = checker,
                    enabledPackages = { synchronized(packages) { packages.toList() } },
                    logger = NoopLogger,
                    monotonicClock = FakeMonotonicClock(),
                ).apply {
                    checkAllRunner.beforeRefreshGateHook = {
                        if (firstGate) {
                            firstGate = false
                            gateEntered.complete(Unit)
                            gateRelease.await()
                        }
                    }
                }

            val firstRun = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)
            withTimeout(1_000L) { gateEntered.await() }
            synchronized(packages) { packages += PackageTarget(PKG_A) }
            val joinedRun = tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true)
            gateRelease.complete(Unit)

            val firstSummary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(2_000L) { firstRun.await() }).value
            val joinedSummary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(2_000L) { joinedRun.await() }).value
            assertEquals(setOf(PKG_A), firstSummary.results.map { it.packageName }.toSet())
            assertEquals(firstSummary, joinedSummary)
            assertEquals(1, checker.calls.count { it == PKG_A })
        }

    @Test
    fun user_initiated_join_clears_the_running_operation_ice_break_scope() =
        withTasks { scope ->
            val gateway = SignalRecordingGateway(newGateway(scope))
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker {
                    started.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    completed()
                }
            val tasks = newTasks(scope, checker, listOf(PackageTarget(PKG_A)), gateway = gateway)

            val first = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)
            withTimeout(2_000L) { started.await() }
            val joined = tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true)
            assertTrue(gateway.clearedScopes.isNotEmpty(), "manual join must clear the operation's old ice-break scope")

            release.complete(Unit)
            withTimeout(2_000L) { first.await() }
            withTimeout(2_000L) { joined.await() }
        }

    @Test
    fun offline_check_all_parks_with_zero_leases_then_network_generation_resumes_remaining_packages() =
        withTasks { scope ->
            val gateway = newGateway(scope)
            gateway.connectivity.offlineSuspended = true
            val packages = (0 until 30).map { PackageTarget("com.example.offline$it") }
            val checker =
                RecordingChecker { req ->
                    val context = requestContext(req)
                    when (val outcome = gateway.withLease(hostEgress(), context) { completed() }) {
                        is NetworkGateway.LeaseOutcome.Executed -> {
                            gateway.reportSignal(hostEgress(), AdapterSignal.Ok, context)
                            outcome.value
                        }

                        is NetworkGateway.LeaseOutcome.Refused -> {
                            WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))
                        }
                    }
                }
            val tasks = newTasks(scope, checker, packages, gateway = gateway)

            val handle = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)
            withTimeout(2_000L) {
                while (handle.stage.value != TaskStage.Queued(TaskWaitReason.WaitingCooldown)) delay(5L)
            }
            assertFalse(handle.stage.value is TaskStage.Terminal)
            assertTrue(checker.calls.isEmpty(), "parking must not drain the remaining packages")
            assertEquals(0, gateway.activeCountForSource("github"))
            assertEquals(0, gateway.activeCountForSource("api.github.com"))
            assertEquals(0, gateway.effectiveCapForSource("github", "github"))

            gateway.notifyNetworkChanged("reconnect")

            val summary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(5_000L) { handle.await() }).value
            assertEquals(30, summary.results.size)
            assertEquals(30, summary.completed)
            assertEquals(30, checker.calls.size)
        }

    @Test
    fun manual_refresh_join_while_parked_probes_ice_break_and_parks_again_when_network_is_still_down() =
        withTasks { scope ->
            val gateway = newGateway(scope)
            gateway.connectivity.offlineSuspended = true
            val probeEntered = CompletableDeferred<Unit>()
            val probeRelease = CompletableDeferred<Unit>()
            val firstProbe = AtomicBoolean(true)
            val checker =
                RecordingChecker { req ->
                    val context = requestContext(req)
                    if (firstProbe.compareAndSet(true, false)) {
                        probeEntered.complete(Unit)
                        probeRelease.await()
                        val outcome =
                            gateway.withLease(hostEgress(), context) {
                                // Simulate the network still being down after the ice-break trial.
                                gateway.connectivity.offlineSuspended = true
                                WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))
                            }
                        when (outcome) {
                            is NetworkGateway.LeaseOutcome.Executed -> {
                                outcome.value
                            }

                            is NetworkGateway.LeaseOutcome.Refused -> {
                                WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))
                            }
                        }
                    } else {
                        val outcome =
                            gateway.withLease(hostEgress(), context) {
                                gateway.reportSignal(hostEgress(), AdapterSignal.Ok, context)
                                completed()
                            }
                        when (outcome) {
                            is NetworkGateway.LeaseOutcome.Executed -> {
                                outcome.value
                            }

                            is NetworkGateway.LeaseOutcome.Refused -> {
                                WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))
                            }
                        }
                    }
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A), PackageTarget(PKG_B)),
                    gateway = gateway,
                )

            val handle = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)
            withTimeout(2_000L) {
                while (handle.stage.value != TaskStage.Queued(TaskWaitReason.WaitingCooldown)) delay(5L)
            }
            val joined = tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true)
            withTimeout(2_000L) { probeEntered.await() }
            withTimeout(2_000L) {
                while (handle.stage.value !is TaskStage.Running) delay(5L)
            }
            probeRelease.complete(Unit)
            withTimeout(2_000L) {
                while (handle.stage.value != TaskStage.Queued(TaskWaitReason.WaitingCooldown)) delay(5L)
            }
            assertFalse(handle.stage.value is TaskStage.Terminal)
            assertEquals(1, checker.calls.size, "the manual refresh must probe at most one ice-break target")

            gateway.notifyNetworkChanged("reconnect")

            val summary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(5_000L) { handle.await() }).value
            val joinedSummary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(5_000L) { joined.await() }).value
            assertEquals(2, summary.results.size)
            assertEquals(summary, joinedSummary)
            assertEquals(3, checker.calls.size, "the requeued probe target and the other package must both be checked")
        }

    @Test
    fun a_refresh_started_by_the_user_ends_with_failures_when_the_network_stays_down() =
        withTasks { scope ->
            val gateway = newGateway(scope)
            gateway.connectivity.offlineSuspended = true
            val checker = RecordingChecker { WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable)) }
            val packages = (0 until 5).map { PackageTarget("com.example.offline$it") }
            val tasks = newTasks(scope, checker, packages, gateway = gateway)

            val handle = tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true)

            val summary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(10_000L) { handle.await() }).value
            assertEquals(5, summary.failed)
            assertTrue(
                summary.results.all {
                    (it.outcome as? TaskOutcome.Failed)?.error?.code == FailureCode.NetworkUnreachable
                },
            )
            assertEquals(1, checker.calls.size, "one app is tried, the rest is not sent into a dead connection")
        }

    @Test
    fun only_the_first_app_of_a_refresh_by_the_user_may_pass_a_pause() =
        withTasks { scope ->
            val retried = Collections.synchronizedList(mutableListOf<String>())
            val checker =
                RecordingChecker { req ->
                    if (currentCoroutineContext()[UserRetry] != null) retried += req.packageName
                    completed()
                }
            val packages = (0 until 10).map { PackageTarget("com.example.app$it") }
            val tasks = newTasks(scope, checker, packages, gateway = newGateway(scope))

            val handle = tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true)

            val summary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(5_000L) { handle.await() }).value
            assertEquals(10, summary.completed)
            assertEquals(listOf("com.example.app0"), retried.toList())
        }

    @Test
    fun online_check_all_fails_only_the_remaining_targets_of_an_attempted_suspended_source() =
        withTasks { scope ->
            val gateway = newGateway(scope)
            val reporter = RecordingDiagnosticReporter()
            val badTarget = PackageTarget("com.example.bad", sourceHost = "bad.example")
            val badTarget2 = PackageTarget("com.example.bad2", sourceHost = "bad.example")
            val badEgress =
                NetworkEgress(
                    host = "bad.example",
                    credentialGroup = "bad.example",
                    trafficClass = NetworkTrafficClass.Metadata,
                    source = NetworkSource.UpdateCheck,
                )
            val checker =
                RecordingChecker { req ->
                    if (req.packageName == badTarget.packageName) {
                        repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                            gateway.reportSignal(badEgress, AdapterSignal.HardFail("http503", isConnectivityError = false))
                        }
                        WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))
                    } else {
                        completed()
                    }
                }
            val tasks =
                newTasks(
                    scope,
                    checker,
                    listOf(PackageTarget(PKG_A), badTarget, badTarget2),
                    gateway = gateway,
                    reporter = reporter,
                )

            val summary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(2_000L) { tasks.checkAll().await() }).value

            assertEquals(1, summary.completed)
            assertEquals(2, summary.failed)
            assertEquals(ChannelGate.HealthState.Suspended, gateway.channelSnapshot("bad.example").state)
            assertEquals(0, gateway.effectiveCapForSource("bad.example", "bad.example"))
            assertTrue(checker.calls.none { it == badTarget2.packageName }, "the suspended source tail is failed without a request")
            val failed = summary.results.filter { it.packageName != PKG_A }
            assertEquals(2, failed.size)
            failed.forEach { result ->
                val failure = assertIs<TaskOutcome.Failed>(result.outcome).error
                assertEquals(FailureCode.NetworkUnreachable, failure.code)
            }
            val drained =
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .single { it.fallbackKind == "SuspendedSourceTailDrained" }
            assertEquals(DiagnosticSeverity.WARN, drained.severity)
            assertEquals("check-all-drain", drained.stage)
            assertEquals("bad.example", drained.host)
            assertEquals("2", drained.extraData["drainedCount"])
        }

    @Test
    fun cancelling_parked_check_all_settles_terminally_without_leaking_a_watchdog_or_operation() =
        withTasks { scope ->
            val gateway = newGateway(scope)
            gateway.connectivity.offlineSuspended = true
            val reporter = RecordingDiagnosticReporter()
            val checker = RecordingChecker { completed() }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A)),
                    zeroProgressTimeoutMs = 40L,
                    reporter = reporter,
                    gateway = gateway,
                )

            val handle = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)
            withTimeout(2_000L) {
                while (handle.stage.value != TaskStage.Queued(TaskWaitReason.WaitingCooldown)) delay(5L)
            }
            delay(120L)
            assertTrue(
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .none { it.fallbackKind == "ZeroProgressWatchdog" },
                "a parked check-all has no watchdog to expire",
            )
            assertTrue(checker.calls.isEmpty())

            tasks.cancelAll()
            assertIs<TaskOutcome.Cancelled>(withTimeout(2_000L) { handle.await() })
            assertEquals(TaskStage.Terminal, handle.stage.value)
            assertTrue(checker.calls.isEmpty())

            gateway.connectivity.offlineSuspended = false
            gateway.notifyNetworkChanged("reconnected")
            val next = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)
            assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(2_000L) { next.await() })
            assertEquals(1, checker.calls.size)
        }

    @Test
    fun check_all_parks_with_waiting_slot_while_github_is_auth_frozen_and_resumes_after_release() =
        withTasks { scope ->
            val gateway = newGateway(scope)
            val freeze = gateway.acquireAuthFreeze(AuthFreezeLease.Scope.GitHubApi, timeoutMs = 60_000L)
            val checker = RecordingChecker { completed() }
            val parks = AtomicInteger(0)
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A)),
                    gateway = gateway,
                    afterCheckAllParkSubscription = { parks.incrementAndGet() },
                )

            val handle = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)
            withTimeout(2_000L) {
                while (handle.stage.value != TaskStage.Queued(TaskWaitReason.WaitingSlot)) delay(5L)
            }
            delay(100L)
            assertEquals(1, parks.get(), "the run sleeps until the sign-in ends")
            assertTrue(checker.calls.isEmpty())
            assertEquals(0, gateway.activeCountForSource("github"))

            freeze.release()

            val summary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(5_000L) { handle.await() }).value
            assertEquals(1, summary.results.size)
            assertEquals(1, checker.calls.size)
        }

    @Test
    fun dead_proxy_with_online_judge_parks_after_three_probes_then_resumes_all_packages_on_generation() =
        withTasks { scope ->
            val gateway =
                newGateway(
                    scope = scope,
                    connectivityJudge = ConnectivityJudge { ConnectivityJudge.Verdict.Online },
                )
            val deadProxy = AtomicBoolean(true)
            val egress =
                NetworkEgress(
                    host = "api.github.com",
                    credentialGroup = "api.github.com",
                    trafficClass = NetworkTrafficClass.Metadata,
                    source = NetworkSource.UpdateCheck,
                )
            val checker =
                RecordingChecker { req ->
                    val context = requestContext(req)
                    when (
                        val outcome =
                            gateway.withLease(egress, context) {
                                if (deadProxy.get()) {
                                    gateway.reportSignal(
                                        egress,
                                        AdapterSignal.HardFail("deadProxy", isConnectivityError = true),
                                        context,
                                    )
                                    WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))
                                } else {
                                    gateway.reportSignal(egress, AdapterSignal.Ok, context)
                                    completed()
                                }
                            }
                    ) {
                        is NetworkGateway.LeaseOutcome.Executed -> {
                            outcome.value
                        }

                        is NetworkGateway.LeaseOutcome.Refused -> {
                            WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))
                        }
                    }
                }
            val packages = (0 until 30).map { PackageTarget("com.example.dead$it", sourceHost = "api.github.com") }
            val tasks = newTasks(scope, checker, packages, gateway = gateway)

            val handle = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)
            withTimeout(2_000L) {
                while (handle.stage.value != TaskStage.Queued(TaskWaitReason.WaitingCooldown)) delay(5L)
            }
            assertFalse(handle.stage.value is TaskStage.Terminal)
            assertEquals(3, checker.calls.size, "only the packets needed to trip Suspended may be probed")
            assertEquals(0, gateway.activeCountForSource("api.github.com"))
            assertEquals(ChannelGate.HealthState.Suspended, gateway.channelSnapshot("api.github.com").state)

            deadProxy.set(false)
            gateway.notifyNetworkChanged("proxy-fixed")

            val summary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(5_000L) { handle.await() }).value
            assertEquals(30, summary.results.size)
            assertEquals(30, summary.completed)
            assertEquals(0, summary.failed)
        }

    @Test
    fun offline_manual_refresh_ice_break_relocks_offline_after_one_probe_and_keeps_the_queue() =
        withTasks { scope ->
            val gateway =
                newGateway(
                    scope = scope,
                    connectivityJudge = ConnectivityJudge { ConnectivityJudge.Verdict.Offline },
                )
            gateway.connectivity.offlineSuspended = true
            val firstProbe = AtomicBoolean(true)
            val probeReported = CompletableDeferred<Unit>()
            val probeRelease = CompletableDeferred<Unit>()
            val checker =
                RecordingChecker { req ->
                    val context = requestContext(req)
                    val egress = hostEgress()
                    when (
                        val outcome =
                            gateway.withLease(egress, context) {
                                if (firstProbe.compareAndSet(true, false)) {
                                    gateway.reportSignal(
                                        egress,
                                        AdapterSignal.HardFail("deadProxy", isConnectivityError = true),
                                        context,
                                    )
                                    probeReported.complete(Unit)
                                    probeRelease.await()
                                    WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))
                                } else {
                                    gateway.reportSignal(egress, AdapterSignal.Ok, context)
                                    completed()
                                }
                            }
                    ) {
                        is NetworkGateway.LeaseOutcome.Executed -> {
                            outcome.value
                        }

                        is NetworkGateway.LeaseOutcome.Refused -> {
                            WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))
                        }
                    }
                }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A), PackageTarget(PKG_B)),
                    gateway = gateway,
                )

            val handle = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)
            withTimeout(2_000L) {
                while (handle.stage.value != TaskStage.Queued(TaskWaitReason.WaitingCooldown)) delay(5L)
            }
            val joined = tasks.checkAll(TaskDemand.ForegroundNeeded, userInitiated = true)
            withTimeout(2_000L) { probeReported.await() }
            assertTrue(gateway.isOfflineSuspended(), "the single failed probe must re-lock offline immediately")
            assertFalse(gateway.connectivity.pendingOfflineIceBreakConfirmation)
            withTimeout(2_000L) {
                while (handle.stage.value !is TaskStage.Running) delay(5L)
            }
            probeRelease.complete(Unit)
            withTimeout(2_000L) {
                while (handle.stage.value != TaskStage.Queued(TaskWaitReason.WaitingCooldown)) delay(5L)
            }
            assertFalse(handle.stage.value is TaskStage.Terminal)
            assertEquals(1, checker.calls.size)

            gateway.notifyNetworkChanged("reconnected")

            val summary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(5_000L) { handle.await() }).value
            val joinedSummary = assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(5_000L) { joined.await() }).value
            assertEquals(2, summary.results.size)
            assertEquals(summary, joinedSummary)
            assertEquals(3, checker.calls.size)
            assertEquals(0, summary.failed)
        }

    @Test
    fun park_rechecks_capacity_after_subscribing_before_entering_select() =
        withTasks { scope ->
            val gateway = newGateway(scope)
            gateway.connectivity.offlineSuspended = true
            val checker = RecordingChecker { completed() }
            val tasks =
                newTasks(
                    scope = scope,
                    checker = checker,
                    packages = listOf(PackageTarget(PKG_A)),
                    gateway = gateway,
                    afterCheckAllParkSubscription = {
                        // The pulse has already been consumed/lost; only the post-subscribe recheck
                        // can observe that capacity is available again.
                        gateway.connectivity.offlineSuspended = false
                    },
                )

            val summary =
                assertIs<TaskOutcome.Completed<UpdateSummary>>(
                    withTimeout(2_000L) { tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false).await() },
                ).value

            assertEquals(1, summary.results.size)
            assertEquals(1, checker.calls.size)
        }

    @Test
    fun github_source_is_suspended_only_when_both_backend_and_github_hops_are_suspended() =
        withTasks { scope ->
            val gateway = newGateway(scope)
            val backendEgress =
                NetworkEgress(
                    host = UpdateEgress.BACKEND_HOST,
                    credentialGroup = "backend",
                    trafficClass = NetworkTrafficClass.Metadata,
                    source = NetworkSource.UpdateCheck,
                )
            val githubEgress = hostEgress()

            repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                gateway.reportSignal(backendEgress, AdapterSignal.HardFail("http503", isConnectivityError = false))
            }
            assertEquals(ChannelGate.HealthState.Suspended, gateway.channelSnapshot(UpdateEgress.BACKEND_HOST).state)
            assertFalse(UpdateTasksHelper.isSourceSuspended("github", gateway))

            repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                gateway.reportSignal(githubEgress, AdapterSignal.HardFail("http503", isConnectivityError = false))
            }
            assertEquals(ChannelGate.HealthState.Suspended, gateway.channelSnapshot("api.github.com").state)
            assertTrue(UpdateTasksHelper.isSourceSuspended("github", gateway))
        }

    @Test
    fun coil_media_lease_release_does_not_churn_parked_check_all() =
        withTasks { scope ->
            val reporter = RecordingDiagnosticReporter()
            val gateway = newGateway(scope = scope, reporter = reporter)
            val badEgress =
                NetworkEgress(
                    host = "bad.example",
                    credentialGroup = "bad.example",
                    trafficClass = NetworkTrafficClass.Metadata,
                    source = NetworkSource.UpdateCheck,
                )
            val target = PackageTarget("com.example.badpark", sourceHost = "bad.example")
            var attempts = 0
            val checker =
                RecordingChecker {
                    attempts += 1
                    if (attempts == 1) {
                        repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                            gateway.reportSignal(
                                badEgress,
                                AdapterSignal.HardFail("http503", isConnectivityError = false),
                            )
                        }
                        WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))
                    } else {
                        completed()
                    }
                }
            val tasks = newTasks(scope, checker, listOf(target), gateway = gateway, reporter = reporter)
            val handle = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)
            withTimeout(2_000L) {
                while (
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .none { it.fallbackKind == "CheckAllParked" }
                ) {
                    delay(5L)
                }
            }

            val mediaEgress =
                NetworkEgress(
                    host = "media.example",
                    credentialGroup = "media:media.example",
                    trafficClass = NetworkTrafficClass.MediaProbe,
                    source = NetworkSource.Browse,
                    sourceKey = "media:media.example",
                )
            val mediaContext =
                NetworkAttemptContext(
                    operationId = "media-release",
                    owner = "tests",
                    demand = TaskDemand.NormalProgress,
                )
            val grant = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(mediaEgress, mediaContext))
            gateway.release(grant.lease)
            delay(150L)

            val beforeRecovery = reporter.events.filterIsInstance<SchedulingFallbackEvent>()
            assertEquals(1, beforeRecovery.count { it.fallbackKind == "CheckAllParked" })
            assertTrue(
                beforeRecovery.none { it.fallbackKind == "CheckAllResumed" },
                "an unrelated media lease release must not resume a still-blocked check-all park",
            )
            assertFalse(handle.stage.value is TaskStage.Terminal)

            gateway.notifyNetworkChanged("proxyChanged")
            val summary =
                assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(5_000L) { handle.await() }).value
            assertEquals(1, summary.completed)
            val resumed =
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .filter { it.fallbackKind == "CheckAllResumed" }
            assertEquals(1, resumed.size)
            assertEquals("availability", resumed.single().detailCode)
        }

    @Test
    fun immediateFailedHandleAwaitHonorsCancellation() =
        runBlocking {
            val handle = UpdateTasksHelper.immediateFailedHandle(TaskFailure(FailureCode.Unexpected))
            val deferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    currentCoroutineContext().cancel()
                    handle.await()
                }

            assertFailsWith<CancellationException> { deferred.await() }
            Unit
        }

    @Test
    fun offline_park_then_proxy_generation_recovery_emits_the_four_diagnostic_nodes_in_order() =
        withTasks { scope ->
            val reporter = RecordingDiagnosticReporter()
            val gateway =
                newGateway(
                    scope = scope,
                    reporter = reporter,
                    connectivityJudge = ConnectivityJudge { ConnectivityJudge.Verdict.Offline },
                )
            val deadProxy = AtomicBoolean(true)
            val egress =
                NetworkEgress(
                    host = "api.github.com",
                    credentialGroup = "api.github.com",
                    trafficClass = NetworkTrafficClass.Metadata,
                    source = NetworkSource.UpdateCheck,
                )
            val checker =
                RecordingChecker { request ->
                    val context = requestContext(request)
                    when (
                        val outcome =
                            gateway.withLease(egress, context) {
                                if (deadProxy.get()) {
                                    gateway.reportSignal(
                                        egress,
                                        AdapterSignal.HardFail("deadProxy", isConnectivityError = true),
                                        context,
                                    )
                                    WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))
                                } else {
                                    gateway.reportSignal(egress, AdapterSignal.Ok, context)
                                    completed()
                                }
                            }
                    ) {
                        is NetworkGateway.LeaseOutcome.Executed -> {
                            outcome.value
                        }

                        is NetworkGateway.LeaseOutcome.Refused -> {
                            WindowCheckOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))
                        }
                    }
                }
            val packages =
                (0 until 3).map { PackageTarget("com.example.park$it", sourceHost = "api.github.com") }
            val tasks = newTasks(scope, checker, packages, gateway = gateway, reporter = reporter)
            val handle = tasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)

            withTimeout(2_000L) {
                while (
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .none { it.fallbackKind == "CheckAllParked" }
                ) {
                    delay(5L)
                }
            }
            deadProxy.set(false)
            gateway.notifyNetworkChanged("proxyChanged")
            val summary =
                assertIs<TaskOutcome.Completed<UpdateSummary>>(withTimeout(5_000L) { handle.await() }).value
            assertEquals(3, summary.completed)
            assertEquals(0, summary.failed)

            val kinds =
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .map { it.fallbackKind }
                    .filter {
                        it in
                            setOf(
                                "ConnectivityVerdictApplied",
                                "CheckAllParked",
                                "NetworkGenerationAdvanced",
                                "CheckAllResumed",
                            )
                    }
            assertEquals(
                listOf(
                    "ConnectivityVerdictApplied",
                    "CheckAllParked",
                    "NetworkGenerationAdvanced",
                    "CheckAllResumed",
                ),
                kinds,
            )
            val events = reporter.events.filterIsInstance<SchedulingFallbackEvent>()
            val verdict = events.first { it.fallbackKind == "ConnectivityVerdictApplied" }
            assertEquals(DiagnosticSeverity.WARN, verdict.severity)
            assertEquals("connectivity-judge", verdict.stage)
            assertEquals("offline", verdict.detailCode)
            val parked = events.first { it.fallbackKind == "CheckAllParked" }
            assertEquals(DiagnosticSeverity.INFO, parked.severity)
            assertEquals("check-all-park", parked.stage)
            assertEquals("waitingCooldown", parked.detailCode)
            assertTrue((parked.extraData["pendingCount"]?.toInt() ?: 0) > 0)
            assertNotNull(parked.extraData["blockedSources"])
            assertNotNull(parked.extraData["networkGen"])
            val advanced = events.first { it.fallbackKind == "NetworkGenerationAdvanced" }
            assertEquals("proxyChanged", advanced.detailCode)
            assertEquals("network-gateway", advanced.stage)
            assertNotNull(advanced.extraData["networkGeneration"])
            val resumed = events.first { it.fallbackKind == "CheckAllResumed" }
            assertEquals("availability", resumed.detailCode)
            assertNotNull(resumed.extraData["parkedMs"])
            assertNotNull(resumed.extraData["networkGen"])
            assertTrue(
                events.none { event ->
                    event.extraData.values.any { value ->
                        value.contains("://") || value.contains("@") || value.contains("password", ignoreCase = true)
                    }
                },
                "new lifecycle diagnostics must not carry raw URLs/queries/credentials",
            )
        }

    private fun withTasks(block: suspend (CoroutineScope) -> Unit) =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                block(scope)
            } finally {
                scope.cancel()
            }
        }

    @Suppress("LongParameterList")
    private fun newTasks(
        scope: CoroutineScope,
        checker: UpdateWindowChecker,
        packages: List<PackageTarget>,
        inFlightCap: Int = 6,
        stopTimeoutMs: Long = 5_000L,
        pendingReplacementTimeoutMs: Long = UpdateTasksImpl.DEFAULT_PENDING_REPLACEMENT_TIMEOUT_MS,
        zeroProgressTimeoutMs: Long = 45_000L,
        clock: MonotonicClock = FakeMonotonicClock(),
        reporter: DiagnosticReporter = RecordingDiagnosticReporter(),
        gateway: NetworkGateway? = null,
        beforeCheckAllRefreshGate: (suspend () -> Unit)? = null,
        afterCheckAllRefreshGateClosed: (suspend () -> Unit)? = null,
        afterCheckAllParkSubscription: (suspend () -> Unit)? = null,
    ): UpdateTasksImpl =
        UpdateTasksImpl(
            scope = scope,
            checker = checker,
            enabledPackages = { packages },
            logger = NoopLogger,
            monotonicClock = clock,
            gateway = gateway,
            reporter = reporter,
            inFlightCap = inFlightCap,
            stopConfirmTimeoutMs = stopTimeoutMs,
            pendingReplacementTimeoutMs = pendingReplacementTimeoutMs,
            zeroProgressTimeoutMs = zeroProgressTimeoutMs,
        ).apply {
            checkAllRunner.beforeRefreshGateHook = beforeCheckAllRefreshGate
            checkAllRunner.afterRefreshGateClosedHook = afterCheckAllRefreshGateClosed
            checkAllRunner.afterParkSubscriptionHook = afterCheckAllParkSubscription
        }

    private suspend fun requestContext(request: WindowCheckRequest): NetworkAttemptContext =
        NetworkAttemptContext(
            operationId = request.operationId,
            owner = "UpdateTasks",
            attemptId = "window",
            parentOperationId = request.parentOperationId,
            demand = request.demand,
            userInitiated = request.userInitiated,
            userTappedRetry = currentCoroutineContext()[UserRetry] != null,
            demandProvider = request.demandProvider,
            userInitiatedProvider = request.userInitiatedProvider,
        )

    private fun hostEgress(): NetworkEgress =
        NetworkEgress(
            host = "api.github.com",
            credentialGroup = "github-core:anon",
            trafficClass = NetworkTrafficClass.Metadata,
            source = NetworkSource.UpdateCheck,
        )

    private fun newGateway(
        scope: CoroutineScope,
        clock: MonotonicClock = FakeMonotonicClock(),
        reporter: RecordingDiagnosticReporter = RecordingDiagnosticReporter(),
        config: NetworkGatewayConfig = NetworkGatewayConfig(),
        connectivityJudge: ConnectivityJudge = ConnectivityJudge { ConnectivityJudge.Verdict.Online },
    ): DefaultNetworkGateway {
        val tracker = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
        val cooldownSource = DefaultEgressCooldownSource(FakeRateLimitRepository(), tracker, clock)
        return DefaultNetworkGateway(
            cooldownSource = cooldownSource,
            monotonicClock = clock,
            reporter = reporter,
            scope = scope,
            connectivityJudge = connectivityJudge,
            initialConfig = config,
        )
    }

    // One global slot: the last emergency slot only wakes real ForegroundNeeded waiters, matching UpdateTasks demand.
    private fun singleSlotConfig(): NetworkGatewayConfig =
        NetworkGatewayConfig(
            controlPoolMaxConcurrent = 1,
            globalMaxConcurrent = 1,
            hostMaxConcurrent = 1,
            credentialGroupMaxConcurrent = 1,
            sourceMaxConcurrent = 1,
        )

    private fun executedOutcome(outcome: NetworkGateway.LeaseOutcome<WindowCheckOutcome>): WindowCheckOutcome =
        when (outcome) {
            is NetworkGateway.LeaseOutcome.Executed -> outcome.value
            is NetworkGateway.LeaseOutcome.Refused -> error("unexpected gateway refusal: ${outcome.admission}")
        }

    private fun hasGatewayWaitSignal(reporter: RecordingDiagnosticReporter): Boolean =
        reporter.events
            .filterIsInstance<NetworkAdmissionOutcome>()
            .any { it.decision == "waitSignal" }

    private fun completed(updateAvailable: Boolean = false): WindowCheckOutcome =
        WindowCheckOutcome.Completed(
            UpdateCheckResult(
                availability = if (updateAvailable) UpdateAvailability.UpdateAvailable else UpdateAvailability.UpToDate,
                reason = if (updateAvailable) UpdateReason.VERSION_ADVANCED else UpdateReason.UP_TO_DATE,
            ),
        )

    private class SignalRecordingGateway(
        private val delegate: DefaultNetworkGateway,
    ) : NetworkGateway by delegate {
        private val lock = Any()
        private val recorded = mutableListOf<AdapterSignal>()
        val signals: List<AdapterSignal> get() = synchronized(lock) { recorded.toList() }
        private val clearedScopeList = mutableListOf<String>()
        val clearedScopes: List<String> get() = synchronized(lock) { clearedScopeList.toList() }
        val reevaluateCalls = AtomicInteger(0)

        override fun clearIceBreakScope(scopeKey: String) {
            synchronized(lock) { clearedScopeList += scopeKey }
            delegate.clearIceBreakScope(scopeKey)
        }

        override suspend fun reevaluateWaiters() {
            reevaluateCalls.incrementAndGet()
            delegate.reevaluateWaiters()
        }

        override suspend fun reportSignal(
            egress: NetworkEgress,
            signal: AdapterSignal,
            context: NetworkAttemptContext?,
        ) {
            synchronized(lock) { recorded += signal }
            delegate.reportSignal(egress, signal, context)
        }
    }

    private class ReevaluateBlockingGateway(
        private val delegate: NetworkGateway,
        private val blockOnCall: Int,
        val entered: CompletableDeferred<Unit>,
        private val release: CompletableDeferred<Unit>,
    ) : NetworkGateway by delegate {
        private val calls = AtomicInteger(0)

        override suspend fun reevaluateWaiters() {
            if (calls.incrementAndGet() == blockOnCall) {
                entered.complete(Unit)
                release.await()
            } else {
                delegate.reevaluateWaiters()
            }
        }
    }

    private class BlockingFirstCancelledWindowReporter(
        private val taskKey: String,
    ) : DiagnosticReporter {
        private val lock = Any()
        private val recorded = mutableListOf<DiagnosticEvent>()
        val blocked = CompletableDeferred<Unit>()
        val releaseBlocked = CompletableDeferred<Unit>()
        private var blockedOnce = false

        val events: List<DiagnosticEvent>
            get() = synchronized(lock) { recorded.toList() }

        override fun report(event: DiagnosticEvent) {
            synchronized(lock) { recorded += event }
            val shouldBlock =
                event is UpdateTaskOutcomeEvent && event.taskKey == taskKey && event.outcome == "cancelled"
            if (shouldBlock && !blockedOnce) {
                blockedOnce = true
                blocked.complete(Unit)
                // The event is reported while the registry lock is held; block this thread so the
                // test can detach the pending waiter before promotion runs.
                runBlocking { releaseBlocked.await() }
            }
        }
    }

    private class RecordingChecker(
        private val behavior: suspend (WindowCheckRequest) -> WindowCheckOutcome,
    ) : UpdateWindowChecker {
        private val mutex = Mutex()
        private val running = AtomicInteger(0)
        val calls = mutableListOf<String>()

        @Volatile
        var maxRunning: Int = 0

        override suspend fun check(request: WindowCheckRequest): WindowCheckOutcome {
            val concurrent = running.incrementAndGet()
            if (concurrent > maxRunning) maxRunning = concurrent
            mutex.withLock { calls += request.packageName }
            return try {
                behavior(request)
            } finally {
                running.decrementAndGet()
            }
        }
    }

    private companion object {
        const val PKG_A = "com.example.a"
        const val PKG_B = "com.example.b"
    }
}
