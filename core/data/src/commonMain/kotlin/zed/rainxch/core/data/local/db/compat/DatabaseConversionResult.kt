package zed.rainxch.core.data.local.db.compat

internal sealed interface DatabaseConversionResult {
    val sourceVersion: Int

    data class NoConversion(
        override val sourceVersion: Int,
    ) : DatabaseConversionResult

    data class BackedUpForUpgrade(
        override val sourceVersion: Int,
        val backupPath: String,
    ) : DatabaseConversionResult

    data class SalvagedFromNewer(
        override val sourceVersion: Int,
        val backupPath: String,
        val droppedTables: Set<String>,
        val copiedTables: Set<String>,
        val skippedTables: Set<String>,
    ) : DatabaseConversionResult

    data class Recreated(
        override val sourceVersion: Int,
        val backupPath: String,
        val reason: CompatibilityPlan.Reason,
        val missingTable: String? = null,
        val missingColumn: String? = null,
    ) : DatabaseConversionResult

    data class ResetAfterFailedSalvage(
        override val sourceVersion: Int,
        val backupPath: String,
        val cause: Throwable,
    ) : DatabaseConversionResult
}
