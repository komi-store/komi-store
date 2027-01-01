package zed.rainxch.apps.presentation

import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.PackageCheckResult
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.UpdateSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppsUpdateCheckPolicyTest {
    @Test
    fun all_failed_summary_does_not_update_last_checked_and_sets_three_minute_backoff() {
        val initial = AppsUpdateCheckPolicy.CooldownState(lastAutoCheckTimestamp = 1_000L)
        val allFailed =
            UpdateSummary(
                listOf(
                    PackageCheckResult("pkg.a", TaskOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))),
                    PackageCheckResult("pkg.b", TaskOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))),
                ),
            )
        val completedAt = 10_000_000L

        val settlement = AppsUpdateCheckPolicy.settleOutcome(TaskOutcome.Completed(allFailed), completedAt, initial)

        assertNull(settlement.updatedLastCheckedTimestamp)
        assertEquals(1_000L, settlement.cooldownState.lastAutoCheckTimestamp)
        assertEquals(completedAt + AppsUpdateCheckPolicy.AUTO_FAILURE_BACKOFF_MS, settlement.cooldownState.autoFailureBackoffUntilMs)
        assertFalse(
            AppsUpdateCheckPolicy.shouldAutoCheck(
                nowMs = completedAt + 60_000L,
                oldestTrackedCheckMs = 0L,
                state = settlement.cooldownState,
            ),
        )
        assertTrue(
            AppsUpdateCheckPolicy.shouldAutoCheck(
                nowMs = completedAt + AppsUpdateCheckPolicy.AUTO_FAILURE_BACKOFF_MS,
                oldestTrackedCheckMs = 0L,
                state = settlement.cooldownState,
            ),
        )
    }

    @Test
    fun a_check_that_reached_nothing_names_the_reason_and_a_partial_one_stays_silent() {
        val offline = PackageCheckResult("pkg.a", TaskOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable)))
        val paused = PackageCheckResult("pkg.b", TaskOutcome.Failed(TaskFailure(FailureCode.CooldownActive)))
        val gone = PackageCheckResult("pkg.c", TaskOutcome.Failed(TaskFailure(FailureCode.TargetNotFound)))
        val checked =
            PackageCheckResult(
                "pkg.d",
                TaskOutcome.Completed(UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)),
            )

        fun reasonFor(vararg results: PackageCheckResult) =
            AppsUpdateCheckPolicy.blockedReason(TaskOutcome.Completed(UpdateSummary(results.toList())))

        assertEquals(FailureCode.NetworkUnreachable, reasonFor(paused, offline))
        assertEquals(FailureCode.CooldownActive, reasonFor(paused, gone))
        assertNull(reasonFor(gone))
        assertNull(reasonFor(checked, offline))
        assertNull(reasonFor())
        assertNull(AppsUpdateCheckPolicy.blockedReason(TaskOutcome.Cancelled))
    }

    @Test
    fun partial_success_summary_updates_last_checked_and_clears_failure_backoff() {
        val initial =
            AppsUpdateCheckPolicy.CooldownState(
                lastAutoCheckTimestamp = 1_000L,
                autoFailureBackoffUntilMs = 20_000_000L,
            )
        val partial =
            UpdateSummary(
                listOf(
                    PackageCheckResult(
                        "pkg.a",
                        TaskOutcome.Completed(UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)),
                    ),
                    PackageCheckResult("pkg.b", TaskOutcome.Failed(TaskFailure(FailureCode.TargetNotFound))),
                ),
            )
        val completedAt = 15_000_000L

        val settlement = AppsUpdateCheckPolicy.settleOutcome(TaskOutcome.Completed(partial), completedAt, initial)

        assertEquals(completedAt, settlement.updatedLastCheckedTimestamp)
        assertEquals(completedAt, settlement.cooldownState.lastAutoCheckTimestamp)
        assertEquals(0L, settlement.cooldownState.autoFailureBackoffUntilMs)
    }

    @Test
    fun empty_tracked_summary_still_records_last_checked_at_terminal_time() {
        val initial = AppsUpdateCheckPolicy.CooldownState()
        val completedAt = 5_000_000L

        val settlement =
            AppsUpdateCheckPolicy.settleOutcome(
                TaskOutcome.Completed(UpdateSummary(emptyList())),
                completedAt,
                initial,
            )

        assertEquals(completedAt, settlement.updatedLastCheckedTimestamp)
        assertEquals(completedAt, settlement.cooldownState.lastAutoCheckTimestamp)
    }

    @Test
    fun failed_outcome_sets_backoff_from_terminal_time_except_cooldown_active() {
        val initial = AppsUpdateCheckPolicy.CooldownState(lastAutoCheckTimestamp = 1_000L, autoFailureBackoffUntilMs = 2_000L)
        val completedAt = 50_000_000L

        val networkFailed =
            AppsUpdateCheckPolicy.settleOutcome(
                TaskOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable)),
                completedAt,
                initial,
            )
        assertNull(networkFailed.updatedLastCheckedTimestamp)
        assertEquals(
            completedAt + AppsUpdateCheckPolicy.AUTO_FAILURE_BACKOFF_MS,
            networkFailed.cooldownState.autoFailureBackoffUntilMs,
        )

        val cooldownBlocked =
            AppsUpdateCheckPolicy.settleOutcome(
                TaskOutcome.Failed(TaskFailure(FailureCode.CooldownActive, retryAfterMs = 2_000L)),
                completedAt,
                initial,
            )
        assertNull(cooldownBlocked.updatedLastCheckedTimestamp)
        assertEquals(initial, cooldownBlocked.cooldownState)
    }

    @Test
    fun slow_scan_cooldown_starts_after_terminal_completion_not_start_time() {
        val startedAt = 10_000_000L
        val finishedAt = startedAt + 35 * 60 * 1000L
        val okSummary =
            UpdateSummary(
                listOf(
                    PackageCheckResult(
                        "pkg.a",
                        TaskOutcome.Completed(UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)),
                    ),
                ),
            )

        val settlement =
            AppsUpdateCheckPolicy.settleOutcome(
                TaskOutcome.Completed(okSummary),
                completedAtMs = finishedAt,
                currentState = AppsUpdateCheckPolicy.CooldownState(),
            )

        assertFalse(
            AppsUpdateCheckPolicy.shouldAutoCheck(
                nowMs = finishedAt + 1_000L,
                oldestTrackedCheckMs = startedAt,
                state = settlement.cooldownState,
            ),
        )
        assertTrue(
            AppsUpdateCheckPolicy.shouldAutoCheck(
                nowMs = finishedAt + AppsUpdateCheckPolicy.UPDATE_CHECK_COOLDOWN_MS,
                oldestTrackedCheckMs = startedAt,
                state = settlement.cooldownState,
            ),
        )
    }

    @Test
    fun cancelled_outcome_leaves_state_and_timestamp_unchanged() {
        val initial = AppsUpdateCheckPolicy.CooldownState(lastAutoCheckTimestamp = 5_000L, autoFailureBackoffUntilMs = 9_000L)

        val settlement = AppsUpdateCheckPolicy.settleOutcome(TaskOutcome.Cancelled, 100_000L, initial)

        assertNull(settlement.updatedLastCheckedTimestamp)
        assertEquals(initial, settlement.cooldownState)
    }
}
