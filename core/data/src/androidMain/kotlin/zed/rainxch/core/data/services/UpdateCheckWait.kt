package zed.rainxch.core.data.services

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskHandle
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.TaskStage
import zed.rainxch.core.domain.scheduling.UpdateSummary

internal const val QUEUED_WAIT_BUDGET_MS = 15_000L

// Background workers may only spend a bounded window waiting while checkAll is parked with no
// active work. Only a continuous Queued stage counts: any transition back to Running (or any other
// non-queued stage) cancels/resets the 15s timer. On expiry we detach this waiter; the operation
// itself keeps its own lifecycle and the worker reports/retries using the DB state.
internal suspend fun awaitUpdateCheckWithQueuedBudget(
    handle: TaskHandle<UpdateSummary>,
    queuedBudgetMs: Long = QUEUED_WAIT_BUDGET_MS,
    reporter: DiagnosticReporter = NoOpDiagnosticReporter,
): TaskOutcome<UpdateSummary>? =
    coroutineScope {
        val outcome = async(start = CoroutineStart.UNDISPATCHED) { handle.await() }
        val queuedExpired = CompletableDeferred<Unit>()
        val queuedWatcher =
            launch {
                while (true) {
                    handle.stage.first { it is TaskStage.Queued }
                    val leftQueued =
                        withTimeoutOrNull(queuedBudgetMs) {
                            handle.stage.first { it !is TaskStage.Queued }
                            true
                        }
                    if (leftQueued == null) {
                        queuedExpired.complete(Unit)
                        return@launch
                    }
                }
            }
        try {
            select<TaskOutcome<UpdateSummary>?> {
                outcome.onAwait { it }
                queuedExpired.onAwait {
                    reporter.report(
                        SchedulingFallbackEvent(
                            fallbackKind = "WorkerParkedDetach",
                            severity = DiagnosticSeverity.WARN,
                            outcome = "detached",
                            stage = "update-check-worker",
                            detailCode = "queuedTimeout",
                            extraData = mapOf("queuedBudgetMs" to queuedBudgetMs.toString()),
                        ),
                    )
                    handle.detachWait()
                    null
                }
            }
        } finally {
            queuedWatcher.cancel()
            if (!outcome.isCompleted) outcome.cancel()
        }
    }
