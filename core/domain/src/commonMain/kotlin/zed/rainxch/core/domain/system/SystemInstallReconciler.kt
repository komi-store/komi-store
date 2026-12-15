package zed.rainxch.core.domain.system

enum class SystemInstallReconcileOutcome {
    // The target version is now installed; the parked APK and pending row were settled.
    SETTLED,

    // The target is not installed / still on an older version. The installer gate was released
    // and the downloaded APK was retained as a parked install ready to be launched again.
    RETURNED_TO_PARKED,

    // The installer is still running or the system could not be queried; nothing was mutated.
    STILL_PENDING,
}

data class SystemInstallReconcileItem(
    val packageName: String,
    val outcome: SystemInstallReconcileOutcome,
    val targetVersionName: String? = null,
    val targetVersionCode: Long? = null,
    val installedVersionName: String? = null,
    val installedVersionCode: Long? = null,
    val reason: String? = null,
)

data class SystemInstallReconcileResult(
    val items: List<SystemInstallReconcileItem> = emptyList(),
) {
    val settledPackages: List<String>
        get() = items.filter { it.outcome == SystemInstallReconcileOutcome.SETTLED }.map { it.packageName }

    val returnedToParkedPackages: List<String>
        get() = items.filter { it.outcome == SystemInstallReconcileOutcome.RETURNED_TO_PARKED }.map { it.packageName }

    val stillPendingPackages: List<String>
        get() = items.filter { it.outcome == SystemInstallReconcileOutcome.STILL_PENDING }.map { it.packageName }

    val changed: Boolean
        get() = settledPackages.isNotEmpty() || returnedToParkedPackages.isNotEmpty()

    fun itemFor(packageName: String): SystemInstallReconcileItem? =
        items.firstOrNull { it.packageName == packageName }
}

interface SystemInstallReconciler {
    // Idempotent foreground entry point (Android ON_RESUME). It only releases pending rows or
    // in-memory delegated entries it can prove have been settled/returned to parked.
    suspend fun reconcilePendingSystemInstalls(): SystemInstallReconcileResult
}
