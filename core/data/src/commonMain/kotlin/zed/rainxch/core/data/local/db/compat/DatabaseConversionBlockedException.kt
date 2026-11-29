package zed.rainxch.core.data.local.db.compat

internal class DatabaseConversionBlockedException(
    val sourceVersion: Int,
    val plan: CompatibilityPlan,
    val reason: Reason = Reason.BACKUP_FAILED,
    val backupPath: String? = null,
) : IllegalStateException(
        when (reason) {
            Reason.BACKUP_FAILED -> {
                "Database conversion blocked: the backup of source version $sourceVersion failed, so the " +
                    "live database was left untouched and Room was not opened"
            }

            Reason.UNREADABLE_DATABASE -> {
                "Database conversion blocked: the database could not be inspected, so the live " +
                    "database was left untouched and Room was not opened; " +
                    "backup at ${backupPath ?: "unavailable"}"
            }
        },
    ) {
    enum class Reason {
        BACKUP_FAILED,
        UNREADABLE_DATABASE,
    }
}
