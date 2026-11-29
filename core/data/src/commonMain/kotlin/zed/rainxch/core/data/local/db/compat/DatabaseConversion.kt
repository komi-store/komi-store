package zed.rainxch.core.data.local.db.compat

internal class DatabaseConversion(
    private val schema: DatabaseSchema,
    private val inspector: DatabaseFileInspector,
    private val files: DatabaseFileOperations,
    private val backupRoot: () -> String,
    private val importer: DatabaseImport,
) {
    constructor(
        schema: DatabaseSchema,
        inspector: DatabaseFileInspector,
        files: DatabaseFileOperations,
        backupRoot: String,
        importer: DatabaseImport,
    ) : this(schema, inspector, files, { backupRoot }, importer)

    fun convert(path: String): DatabaseConversionResult =
        if (!files.exists(path)) {
            DatabaseConversionResult.NoConversion(fromVersion = 0)
        } else {
            when (val probe = inspector.probe(path)) {
                DatabaseProbe.Unreadable -> {
                    throw unreadableFailure(path)
                }

                DatabaseProbe.Missing -> {
                    DatabaseConversionResult.NoConversion(fromVersion = 0)
                }

                is DatabaseProbe.Version -> {
                    when {
                        probe.userVersion == schema.version -> {
                            DatabaseConversionResult.NoConversion(fromVersion = probe.userVersion)
                        }

                        probe.userVersion in schema.migratableFromVersions -> {
                            DatabaseConversionResult.BackedUpForMigration(
                                fromVersion = probe.userVersion,
                                backupPath =
                                    backup(path, probe.userVersion, CompatibilityPlan.Older),
                            )
                        }

                        else -> {
                            fullConversion(path)
                        }
                    }
                }
            }
        }

    private fun fullConversion(path: String): DatabaseConversionResult {
        val inventory = inspector.inspect(path)
        val plan =
            CompatibilityPlanner.plan(
                inventory,
                schema.version,
                schema.contract,
                schema.migratableFromVersions,
            )
        return when (plan) {
            CompatibilityPlan.Fresh,
            CompatibilityPlan.Current,
            -> {
                DatabaseConversionResult.NoConversion(fromVersion = inventory.userVersion)
            }

            CompatibilityPlan.Older -> {
                DatabaseConversionResult.BackedUpForMigration(
                    fromVersion = inventory.userVersion,
                    backupPath = backup(path, inventory.userVersion, plan),
                )
            }

            is CompatibilityPlan.Import -> {
                importTables(path, inventory, plan)
            }

            is CompatibilityPlan.Recreate -> {
                recreate(path, inventory, plan)
            }

            CompatibilityPlan.Unreadable -> {
                throw unreadableFailure(path, inventory.userVersion)
            }
        }
    }

    fun recoverAfterOpenFailure(path: String): DatabaseConversionResult {
        val inventory = inspector.inspect(path)
        if (inventory.unreadable) throw unreadableFailure(path, inventory.userVersion)
        val plan =
            CompatibilityPlanner.plan(
                inventory,
                schema.version,
                schema.contract,
                schema.migratableFromVersions,
            )
        return when (plan) {
            is CompatibilityPlan.Recreate -> {
                recreate(path, inventory, plan)
            }

            CompatibilityPlan.Current -> {
                recreate(
                    path,
                    inventory,
                    CompatibilityPlan.Recreate(CompatibilityPlan.Reason.OPEN_FAILED),
                )
            }

            CompatibilityPlan.Older -> {
                throw DatabaseConversionBlockedException(
                    fromVersion = inventory.userVersion,
                    plan = plan,
                    backupPath = files.copyBackup(path, backupRoot()),
                )
            }

            else -> {
                if (!inventory.integrityOk) {
                    recreate(path, inventory, CompatibilityPlan.Recreate(CompatibilityPlan.Reason.CORRUPT))
                } else {
                    DatabaseConversionResult.NoConversion(fromVersion = inventory.userVersion)
                }
            }
        }
    }

    private fun unreadableFailure(
        path: String,
        fromVersion: Int = 0,
    ): DatabaseConversionBlockedException {
        val backupPath = files.copyBackup(path, backupRoot())
        return DatabaseConversionBlockedException(
            fromVersion = fromVersion,
            plan = CompatibilityPlan.Unreadable,
            reason = DatabaseConversionBlockedException.Reason.UNREADABLE_DATABASE,
            backupPath = backupPath,
        )
    }

    private fun importTables(
        path: String,
        inventory: SchemaInventory,
        plan: CompatibilityPlan.Import,
    ): DatabaseConversionResult {
        val backupPath = backup(path, inventory.userVersion, plan)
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
        val backupPath = backup(path, inventory.userVersion, plan)
        files.delete(path)
        return DatabaseConversionResult.Recreated(
            fromVersion = inventory.userVersion,
            backupPath = backupPath,
            reason = plan.reason,
            missingTable = plan.missingTable,
            missingColumn = plan.missingColumn,
        )
    }

    // A failed backup must not fall through to a fresh database: that would destroy the only copy
    // of the data. The exception is the documented fatal startup result.
    private fun backup(
        path: String,
        fromVersion: Int,
        plan: CompatibilityPlan,
    ): String =
        files.copyBackup(path, backupRoot())
            ?: throw DatabaseConversionBlockedException(fromVersion, plan)
}
