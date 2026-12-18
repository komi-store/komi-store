package zed.rainxch.core.data.scheduling

import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.UpdateSummary

// WorkManager retries only when zero packages succeeded because the whole check was unreachable
// or rate limited, so the next attempt can cross the cooldown window.
internal fun shouldRetryUpdateCheck(outcome: TaskOutcome<UpdateSummary>): Boolean =
    when (outcome) {
        is TaskOutcome.Failed -> {
            outcome.error.code == FailureCode.NetworkUnreachable ||
                outcome.error.code == FailureCode.CooldownActive
        }

        is TaskOutcome.Completed -> {
            val summary = outcome.value
            summary.total > 0 &&
                summary.completed == 0 &&
                summary.results.all { result ->
                    val failed = result.outcome as? TaskOutcome.Failed
                    failed?.error?.code == FailureCode.NetworkUnreachable ||
                        failed?.error?.code == FailureCode.CooldownActive
                }
        }

        TaskOutcome.Cancelled -> {
            false
        }
    }
