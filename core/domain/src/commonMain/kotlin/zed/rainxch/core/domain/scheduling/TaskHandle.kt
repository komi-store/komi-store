package zed.rainxch.core.domain.scheduling

import kotlinx.coroutines.flow.StateFlow

// One caller's wait on a named operation. Cancelling the caller's own coroutine only detaches its
// wait; the operation keeps running for every other caller that joined it.
interface TaskHandle<T> {
    val stage: StateFlow<TaskStage>

    suspend fun await(): TaskOutcome<T>

    fun detachWait()
}
