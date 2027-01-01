package zed.rainxch.core.domain.system

interface UpdateScheduleManager {
    fun reschedule(intervalHours: Long)

    suspend fun applyAutoUpdateNetworkRule(allowMetered: Boolean)

    fun cancel()
}
