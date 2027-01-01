package zed.rainxch.core.domain.scheduling

sealed interface TaskOutcome<out T> {
    data class Completed<T>(
        val value: T,
    ) : TaskOutcome<T>

    data class Failed(
        val error: TaskFailure,
    ) : TaskOutcome<Nothing>

    data object Cancelled : TaskOutcome<Nothing>
}
