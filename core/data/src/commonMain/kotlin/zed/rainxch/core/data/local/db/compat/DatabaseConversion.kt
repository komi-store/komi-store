package zed.rainxch.core.data.local.db.compat

internal class DatabaseConversion(
    private val schema: DatabaseSchema,
    private val inspector: DatabaseFileInspector,
    private val files: DatabaseFileOperations,
    private val backupRoot: () -> String,
    private val salvage: DatabaseSalvage,
) {
    constructor(
        schema: DatabaseSchema,
        inspector: DatabaseFileInspector,
        files: DatabaseFileOperations,
        backupRoot: String,
        salvage: DatabaseSalvage,
    ) : this(schema, inspector, files, { backupRoot }, salvage)

    fun convert(path: String): DatabaseConversionResult {
        val _ = files.restorePreviousIfOrphaned(path)
        if (!files.exists(path)) {
            return DatabaseConversionResult.NoConversion(sourceVersion = 0)
        }
        repairHotJournalIfPresent(path)
        return when (val probe = inspector.probe(path)) {
            DatabaseProbe.Unreadable -> {
                throw unreadableFailure(path)
            }

            DatabaseProbe.Missing -> {
                DatabaseConversionResult.NoConversion(sourceVersion = 0)
            }

            is DatabaseProbe.Version -> {
                when {
                    probe.userVersion == schema.version -> {
                        DatabaseConversionResult.NoConversion(sourceVersion = probe.userVersion)
                    }

                    probe.userVersion in schema.migratableFromVersions -> {
                        DatabaseConversionResult.BackedUpForUpgrade(
                            sourceVersion = probe.userVersion,
                            backupPath =
                                backup(path, probe.userVersion, CompatibilityPlan.UpgradeFromOlder),
                        )
                    }

                    else -> {
                        fullConversion(path)
                    }
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun repairHotJournalIfPresent(path: String) {
        val needsHotJournalReplay =
            files.isNonEmptyFile("$path-journal") ||
                (files.fileLength(path) == 0L && files.hasNonEmptyRecoverySidecar(path))
        if (!needsHotJournalReplay) return
        try {
            inspector.repairReadWrite(path)
        } catch (_: Exception) {
            // Never detach or delete non-empty -journal/-wal; leave recovery to probe/backup.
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
            CompatibilityPlan.CreateFresh,
            CompatibilityPlan.NoConversion,
            -> {
                DatabaseConversionResult.NoConversion(sourceVersion = inventory.userVersion)
            }

            CompatibilityPlan.UpgradeFromOlder -> {
                DatabaseConversionResult.BackedUpForUpgrade(
                    sourceVersion = inventory.userVersion,
                    backupPath = backup(path, inventory.userVersion, plan),
                )
            }

            is CompatibilityPlan.SalvageFromNewer -> {
                salvageTables(path, inventory, plan)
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

            CompatibilityPlan.NoConversion -> {
                recreate(
                    path,
                    inventory,
                    CompatibilityPlan.Recreate(CompatibilityPlan.Reason.OPEN_FAILED),
                )
            }

            CompatibilityPlan.UpgradeFromOlder -> {
                salvageAfterOpenFailure(path, inventory)
            }

            else -> {
                if (!inventory.integrityOk) {
                    recreate(path, inventory, CompatibilityPlan.Recreate(CompatibilityPlan.Reason.CORRUPT))
                } else {
                    DatabaseConversionResult.NoConversion(sourceVersion = inventory.userVersion)
                }
            }
        }
    }

    private fun unreadableFailure(
        path: String,
        sourceVersion: Int = 0,
    ): DatabaseConversionBlockedException {
        val backupPath = files.copyBackup(path, backupRoot())
        return DatabaseConversionBlockedException(
            sourceVersion = sourceVersion,
            plan = CompatibilityPlan.Unreadable,
            reason = DatabaseConversionBlockedException.Reason.UNREADABLE_DATABASE,
            backupPath = backupPath,
        )
    }

    private fun salvageAfterOpenFailure(
        path: String,
        inventory: SchemaInventory,
    ): DatabaseConversionResult {
        val plan = CompatibilityPlan.UpgradeFromOlder
        val backupPath = backup(path, inventory.userVersion, plan)
        val tables =
            inventory.tables.keys.intersect(
                schema.contract.required.keys + schema.contract.optional.keys,
            )
        return when (val outcome = salvage.salvage(path, tables)) {
            is DatabaseSalvageOutcome.Salvaged -> {
                DatabaseConversionResult.SalvagedFromNewer(
                    sourceVersion = inventory.userVersion,
                    backupPath = backupPath,
                    droppedTables = emptySet(),
                    copiedTables = outcome.copied.copiedTables,
                    skippedTables = outcome.copied.skippedTables,
                )
            }

            is DatabaseSalvageOutcome.Failed -> {
                throw DatabaseConversionBlockedException(
                    sourceVersion = inventory.userVersion,
                    plan = plan,
                    reason = DatabaseConversionBlockedException.Reason.OPEN_FAILED_AFTER_BACKUP,
                    backupPath = backupPath,
                    cause = outcome.cause,
                )
            }
        }
    }

    private fun salvageTables(
        path: String,
        inventory: SchemaInventory,
        plan: CompatibilityPlan.SalvageFromNewer,
    ): DatabaseConversionResult {
        val backupPath = backup(path, inventory.userVersion, plan)
        return when (val outcome = salvage.salvage(path, plan.tables)) {
            is DatabaseSalvageOutcome.Salvaged -> {
                DatabaseConversionResult.SalvagedFromNewer(
                    sourceVersion = inventory.userVersion,
                    backupPath = backupPath,
                    droppedTables = plan.droppedTables,
                    copiedTables = outcome.copied.copiedTables,
                    skippedTables = outcome.copied.skippedTables,
                )
            }

            is DatabaseSalvageOutcome.Failed -> {
                // The pre-salvage backup is the only copy of the newer database now, so removing the
                // unreadable live file is safe: Room creates a fresh current-schema database.
                files.delete(path)
                DatabaseConversionResult.ResetAfterFailedSalvage(
                    sourceVersion = inventory.userVersion,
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
            sourceVersion = inventory.userVersion,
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
        sourceVersion: Int,
        plan: CompatibilityPlan,
    ): String =
        files.copyBackup(path, backupRoot())
            ?: throw DatabaseConversionBlockedException(sourceVersion, plan)
}
