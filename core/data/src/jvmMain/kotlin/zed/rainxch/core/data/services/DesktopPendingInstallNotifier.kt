package zed.rainxch.core.data.services

import zed.rainxch.core.domain.system.PendingInstallNotice
import zed.rainxch.core.domain.system.PendingInstallNotifier

class DesktopPendingInstallNotifier : PendingInstallNotifier {
    override fun notifyPending(notice: PendingInstallNotice) = Unit

    override fun clearPending(packageName: String) = Unit
}
