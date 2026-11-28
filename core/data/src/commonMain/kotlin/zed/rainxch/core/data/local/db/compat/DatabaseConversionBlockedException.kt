package zed.rainxch.core.data.local.db.compat

internal class DatabaseConversionBlockedException(
    val fromVersion: Int,
    val plan: CompatibilityPlan,
    val reason: Reason = Reason.BACKUP_FAILED,
) : IllegalStateException(
        when (reason) {
            Reason.BACKUP_FAILED -> {
                "Database conversion blocked: the version $fromVersion backup failed, so the " +
                    "live database was left untouched and Room was not opened"
            }

            Reason.UNREADABLE_DATABASE -> {
                "Database conversion blocked: the database could not be inspected, so the live " +
                    "database was left untouched and Room was not opened"
            }
        },
    ) {
    enum class Reason {
        BACKUP_FAILED,
        UNREADABLE_DATABASE,
    }
}
