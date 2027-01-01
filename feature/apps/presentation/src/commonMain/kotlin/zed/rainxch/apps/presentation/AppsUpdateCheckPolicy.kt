package zed.rainxch.apps.presentation

import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.UpdateSummary

// Pure Library check-all cooldown and timestamp settlement policy:
// cooldowns start strictly at Terminal completion, and all-failed runs never advance lastCheckedTimestamp.
internal object AppsUpdateCheckPolicy {
    const val UPDATE_CHECK_COOLDOWN_MS = 30 * 60 * 1000L
    const val AUTO_FAILURE_BACKOFF_MS = 3 * 60 * 1000L

    data class CooldownState(
        val lastAutoCheckTimestamp: Long = 0L,
        val autoFailureBackoffUntilMs: Long = 0L,
    )

    data class Settlement(
        val cooldownState: CooldownState,
        val updatedLastCheckedTimestamp: Long?,
    )

    fun shouldAutoCheck(
        nowMs: Long,
        oldestTrackedCheckMs: Long,
        state: CooldownState,
    ): Boolean {
        if (nowMs < state.autoFailureBackoffUntilMs) return false
        val lastCheck = maxOf(state.lastAutoCheckTimestamp, oldestTrackedCheckMs)
        return nowMs - lastCheck >= UPDATE_CHECK_COOLDOWN_MS
    }

    // Null when at least one app got an answer, so a check that worked in part stays silent.
    fun blockedReason(outcome: TaskOutcome<UpdateSummary>): FailureCode? {
        val summary = (outcome as? TaskOutcome.Completed)?.value
        if (summary == null || summary.completed > 0) return null
        val codes = summary.results.mapNotNull { (it.outcome as? TaskOutcome.Failed)?.error?.code }
        return listOf(FailureCode.NetworkUnreachable, FailureCode.CooldownActive).firstOrNull { it in codes }
    }

    fun settleOutcome(
        outcome: TaskOutcome<UpdateSummary>,
        completedAtMs: Long,
        currentState: CooldownState,
    ): Settlement =
        when (outcome) {
            is TaskOutcome.Completed -> {
                val summary = outcome.value
                val allFailed = summary.total > 0 && summary.completed == 0
                if (allFailed) {
                    Settlement(
                        cooldownState =
                            currentState.copy(
                                autoFailureBackoffUntilMs = completedAtMs + AUTO_FAILURE_BACKOFF_MS,
                            ),
                        updatedLastCheckedTimestamp = null,
                    )
                } else {
                    Settlement(
                        cooldownState =
                            CooldownState(
                                lastAutoCheckTimestamp = completedAtMs,
                                autoFailureBackoffUntilMs = 0L,
                            ),
                        updatedLastCheckedTimestamp = completedAtMs,
                    )
                }
            }

            is TaskOutcome.Failed -> {
                if (outcome.error.code == FailureCode.CooldownActive) {
                    Settlement(
                        cooldownState = currentState,
                        updatedLastCheckedTimestamp = null,
                    )
                } else {
                    Settlement(
                        cooldownState =
                            currentState.copy(
                                autoFailureBackoffUntilMs = completedAtMs + AUTO_FAILURE_BACKOFF_MS,
                            ),
                        updatedLastCheckedTimestamp = null,
                    )
                }
            }

            TaskOutcome.Cancelled -> {
                Settlement(
                    cooldownState = currentState,
                    updatedLastCheckedTimestamp = null,
                )
            }
        }
}
