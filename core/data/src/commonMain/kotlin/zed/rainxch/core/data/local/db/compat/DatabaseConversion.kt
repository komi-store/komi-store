package zed.rainxch.core.data.local.db.compat

internal class DatabaseConversion(
    private val schema: DatabaseSchema,
    private val inspector: DatabaseFileInspector,
    private val files: DatabaseFileOperations,
    private val backupRoot: String,
    private val importer: DatabaseImport,
) {
    fun convert(path: String): DatabaseConversionResult {
        if (!files.exists(path)) return DatabaseConversionResult.NoConversion(fromVersion = 0)

        val inventory = inspector.inspect(path)
        return when (val plan = CompatibilityPlanner.plan(inventory, schema.version, schema.contract)) {
            CompatibilityPlan.Fresh,
            CompatibilityPlan.Current,
            -> {
                DatabaseConversionResult.NoConversion(fromVersion = inventory.userVersion)
            }

            CompatibilityPlan.Older -> {
                DatabaseConversionResult.BackedUpForMigration(
                    fromVersion = inventory.userVersion,
                    backupPath = backup(path, inventory, plan),
                )
            }

            is CompatibilityPlan.Import -> {
                importTables(path, inventory, plan)
            }

            is CompatibilityPlan.Recreate -> {
                recreate(path, inventory, plan)
            }

            CompatibilityPlan.Unreadable -> {
                throw DatabaseConversionBlockedException(
                    fromVersion = inventory.userVersion,
                    plan = plan,
                    reason = DatabaseConversionBlockedException.Reason.UNREADABLE_DATABASE,
                )
            }
        }
    }

    private fun importTables(
        path: String,
        inventory: SchemaInventory,
        plan: CompatibilityPlan.Import,
    ): DatabaseConversionResult {
        val backupPath = backup(path, inventory, plan)
        return when (val outcome = importer.import(path, plan.tables)) {
            is DatabaseImportOutcome.Imported -> {
                DatabaseConversionResult.Imported(
                    fromVersion = inventory.userVersion,
                    backupPath = backupPath,
                    droppedTables = plan.droppedTables,
                    copiedTables = outcome.copied.copiedTables,
                    skippedTables = outcome.copied.skippedTables,
                )
            }

            is DatabaseImportOutcome.Failed -> {
                // The pre-import backup is the only copy of the newer database now, so removing the
                // unreadable live file is safe: Room creates a fresh current-schema database.
                files.delete(path)
                DatabaseConversionResult.ResetAfterFailedImport(
                    fromVersion = inventory.userVersion,
                    backupPath = backupPath,
                    cause = outcome.cause,
                )
            }
        }
    }

    private fun recreate(
        path: String,
        inventory: SchemaInventory,
        plan: CompatibilityPlan.Recreate,
    ): DatabaseConversionResult.Recreated {
        val backupPath = backup(path, inventory, plan)
        files.delete(path)
        return DatabaseConversionResult.Recreated(
            fromVersion = inventory.userVersion,
            backupPath = backupPath,
            reason = plan.reason,
        )
    }

    // A failed backup must not fall through to a fresh database: that would destroy the only copy
    // of the data. The exception is the documented fatal startup result.
    private fun backup(
        path: String,
        inventory: SchemaInventory,
        plan: CompatibilityPlan,
    ): String =
        files.copyBackup(path, backupRoot)
            ?: throw DatabaseConversionBlockedException(inventory.userVersion, plan)
}
