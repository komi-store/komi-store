package zed.rainxch.core.data.local.db.compat

internal class DatabaseConversionBlockedException(
    val sourceVersion: Int,
    val plan: CompatibilityPlan,
    val reason: Reason = Reason.BACKUP_FAILED,
    val backupPath: String? = null,
    cause: Throwable? = null,
) : IllegalStateException(
        when (reason) {
            Reason.BACKUP_FAILED -> {
                "Database conversion blocked: the backup of source version $sourceVersion failed, so the " +
                    "live database was left untouched and Room was not opened"
            }

            Reason.OPEN_FAILED_AFTER_BACKUP -> {
                "Database conversion blocked: opening source version $sourceVersion failed after its backup " +
                    "was taken, and salvaging the readable tables did not succeed; the live database was " +
                    "left untouched"
            }

            Reason.UNREADABLE_DATABASE -> {
                "Database conversion blocked: the database could not be inspected, so the live " +
                    "database was left untouched and Room was not opened; " +
                    "backup at ${backupPath ?: "unavailable"}"
            }
        },
        cause,
    ) {
    enum class Reason {
        BACKUP_FAILED,
        OPEN_FAILED_AFTER_BACKUP,
        UNREADABLE_DATABASE,
    }
}
