package zed.rainxch.core.data.services

import zed.rainxch.core.domain.system.UpdateScheduleManager

class DesktopUpdateScheduleManager : UpdateScheduleManager {
    override fun reschedule(intervalHours: Long) {
    }

    override suspend fun applyAutoUpdateNetworkRule(allowMetered: Boolean) {
    }

    override fun cancel() {
    }
}
