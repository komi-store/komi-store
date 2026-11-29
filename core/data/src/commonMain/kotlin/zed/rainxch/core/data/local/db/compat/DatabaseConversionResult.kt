package zed.rainxch.core.data.local.db.compat

internal sealed interface DatabaseConversionResult {
    val fromVersion: Int

    data class NoConversion(
        override val fromVersion: Int,
    ) : DatabaseConversionResult

    data class BackedUpForMigration(
        override val fromVersion: Int,
        val backupPath: String,
    ) : DatabaseConversionResult

    data class Imported(
        override val fromVersion: Int,
        val backupPath: String,
        val droppedTables: Set<String>,
        val copiedTables: Set<String>,
        val skippedTables: Set<String>,
    ) : DatabaseConversionResult

    data class Recreated(
        override val fromVersion: Int,
        val backupPath: String,
        val reason: CompatibilityPlan.Reason,
        val missingTable: String? = null,
        val missingColumn: String? = null,
    ) : DatabaseConversionResult

    data class ResetAfterFailedImport(
        override val fromVersion: Int,
        val backupPath: String,
        val cause: Throwable,
    ) : DatabaseConversionResult
}
