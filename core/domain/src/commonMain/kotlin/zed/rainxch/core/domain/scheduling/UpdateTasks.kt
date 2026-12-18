package zed.rainxch.core.domain.scheduling

import zed.rainxch.core.domain.model.update.UpdateCheckResult

interface UpdateTasks {
    suspend fun checkWindow(
        packageName: String,
        demand: TaskDemand = TaskDemand.ForegroundNeeded,
        userInitiated: Boolean = false,
    ): TaskHandle<UpdateCheckResult>

    suspend fun checkAll(
        demand: TaskDemand = TaskDemand.ForegroundNeeded,
        userInitiated: Boolean = false,
    ): TaskHandle<UpdateSummary>

    suspend fun cancelWindow(packageName: String)

    suspend fun cancelAll()

    suspend fun resetSoftState()
}
