package zed.rainxch.core.data.scheduling

import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.TaskDemand

data class NetworkAttemptContext(
    val operationId: String,
    val owner: String,
    val attemptId: String? = null,
    val parentOperationId: String? = null,
    val demand: TaskDemand = TaskDemand.NormalProgress,
    val userInitiated: Boolean = false,
    val userTappedRetry: Boolean = false,
    val hasNextHop: Boolean = false,
    val demandProvider: (() -> TaskDemand)? = null,
    val userInitiatedProvider: (() -> Boolean)? = null,
    val residency: RequestResidency = RequestResidency.Unspecified,
    val residencyProvider: (() -> RequestResidency)? = null,
) {
    val isComplete: Boolean
        get() = operationId.isNotBlank() && owner.isNotBlank()

    fun effectiveDemand(): TaskDemand = demandProvider?.invoke() ?: demand

    fun effectiveUserInitiated(): Boolean = userInitiatedProvider?.invoke() ?: userInitiated

    fun effectiveUserTappedRetry(): Boolean = userTappedRetry

    fun effectiveResidency(): RequestResidency = residencyProvider?.invoke() ?: residency
}
