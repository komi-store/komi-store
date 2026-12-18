package zed.rainxch.core.data.scheduling

import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskWaitReason

internal data class WindowCheckRequest(
    val packageName: String,
    val operationId: String,
    val parentOperationId: String? = null,
    val demand: TaskDemand = TaskDemand.NormalProgress,
    val userInitiated: Boolean = false,
    val demandProvider: (() -> TaskDemand)? = null,
    val userInitiatedProvider: (() -> Boolean)? = null,
    val onWait: (TaskWaitReason) -> Unit = {},
    val onGranted: () -> Unit = {},
    val beforeNetwork: suspend () -> Boolean = { true },
)

internal fun interface UpdateWindowChecker {
    suspend fun check(request: WindowCheckRequest): WindowCheckOutcome
}

internal sealed interface WindowCheckOutcome {
    data class Completed(
        val result: UpdateCheckResult,
    ) : WindowCheckOutcome

    data object PackageNotTracked : WindowCheckOutcome

    data object CheckDisabled : WindowCheckOutcome

    data class Failed(
        val failure: TaskFailure,
    ) : WindowCheckOutcome
}
