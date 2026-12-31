package zed.rainxch.core.domain.system

interface PendingInstallNotifier {
    fun notifyPending(notice: PendingInstallNotice)

    fun clearPending(packageName: String)
}

data class PendingInstallNotice(
    val packageName: String,
    val repoOwner: String,
    val repoName: String,
    val sourceHost: String?,
    val appName: String,
    val versionTag: String,
)
