package zed.rainxch.core.data.local.db.compat

@Suppress("TooManyFunctions")
internal class DatabaseConversion(
    private val schema: DatabaseSchema,
    private val inspector: DatabaseFileInspector,
    private val files: DatabaseFileOperations,
    private val backupRoots: () -> List<String>,
    private val salvage: DatabaseSalvage,
) {
    private val notices = RecoveryNoticeStore(files)

    constructor(
        schema: DatabaseSchema,
        inspector: DatabaseFileInspector,
        files: DatabaseFileOperations,
        backupRoot: String,
        salvage: DatabaseSalvage,
    ) : this(schema, inspector, files, { listOf(backupRoot) }, salvage)

    fun convert(path: String): DatabaseConversionResult {
        val _ = files.restorePreviousIfOrphaned(path)
        val marker = unfinishedRecoveryMarker(path)
        if (files.readText(marker) == null) return convertStored(path)
        val result =
            if (files.exists(path)) {
                repairHotJournalIfPresent(path)
                recoverAfterOpenFailure(path)
            } else {
                convertStored(path)
            }
        files.delete(marker)
        return result
    }

    private fun convertStored(path: String): DatabaseConversionResult {
        if (!files.exists(path)) {
            // An interrupted swap left the database under its other name and it could not be moved back yet.
            if (files.exists("$path.previous")) throw unreadableFailure()
            return DatabaseConversionResult.NoConversion(sourceVersion = 0)
        }
        repairHotJournalIfPresent(path)
        return when (val probe = inspector.probe(path)) {
            DatabaseProbe.Unreadable -> {
                throw unreadableFailure()
            }

            DatabaseProbe.Damaged -> {
                recoverAfterOpenFailure(path)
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

            is CompatibilityPlan.SalvageFromNewer,
            is CompatibilityPlan.Recreate,
            -> {
                recover(path, inventory, plan)
            }

            CompatibilityPlan.Unreadable -> {
                throw unreadableFailure(inventory.userVersion)
            }
        }
    }

    fun recoverAfterOpenFailure(path: String): DatabaseConversionResult {
        val inventory = inspector.inspect(path)
        val plan =
            CompatibilityPlanner.plan(
                inventory,
                schema.version,
                schema.contract,
                schema.migratableFromVersions,
            )
        return when (plan) {
            CompatibilityPlan.CreateFresh -> {
                DatabaseConversionResult.NoConversion(sourceVersion = inventory.userVersion)
            }

            CompatibilityPlan.Unreadable -> {
                throw unreadableFailure(inventory.userVersion)
            }

            else -> {
                recover(path, inventory, plan)
            }
        }
    }

    private fun unreadableFailure(sourceVersion: Int = 0): DatabaseConversionBlockedException =
        DatabaseConversionBlockedException(
            sourceVersion = sourceVersion,
            plan = CompatibilityPlan.Unreadable,
            reason = DatabaseConversionBlockedException.Reason.UNREADABLE_DATABASE,
        )

    private fun recover(
        path: String,
        inventory: SchemaInventory,
        plan: CompatibilityPlan,
    ): DatabaseConversionResult {
        val backupPath = backup(path, inventory.userVersion, plan)
        val salvagePlan = plan as? CompatibilityPlan.SalvageFromNewer
        val tables =
            salvagePlan?.tables
                ?: inventory.tables.keys.intersect(schema.contract.required.keys + schema.contract.optional.keys)
        val hiddenByDamage = if (inventory.integrityOk) emptySet() else schema.contract.required.keys - inventory.tables.keys

        fun salvaged(copied: TableCopyResult): DatabaseConversionResult =
            DatabaseConversionResult.SalvagedFromNewer(
                sourceVersion = inventory.userVersion,
                backupPath = backupPath,
                droppedTables = salvagePlan?.droppedTables.orEmpty(),
                copiedTables = copied.copiedTables,
                skippedTables = copied.skippedTables + hiddenByDamage,
                filledTables = copied.filledTables,
            )

        return when (val outcome = salvage.salvage(path, tables) { copied -> announce(path, salvaged(copied)) }) {
            is DatabaseSalvageOutcome.Salvaged -> {
                salvaged(outcome.copied)
            }

            DatabaseSalvageOutcome.NothingCopied -> {
                if (!mayStartEmpty(inventory)) throw salvageFailure(inventory, plan, backupPath)
                recreate(path, inventory, plan, backupPath)
            }

            is DatabaseSalvageOutcome.Failed -> {
                if (outcome.duringSwap) finishAtNextStart(path)
                if (inventory.integrityOk || !outcome.cause.isDatabaseDamage()) {
                    throw salvageFailure(inventory, plan, backupPath, outcome.cause)
                }
                recreate(path, inventory, plan, backupPath)
            }
        }
    }

    // Saved before the live file is touched, so that a crash right after the swap still leaves an explanation.
    private fun announce(
        path: String,
        result: DatabaseConversionResult,
    ) {
        result.toNotice()?.let { notice -> notices.save(path, notice) }
    }

    // Windows keeps a file locked that Room failed to open, until the process ends. It can then be neither
    // replaced nor deleted, so the next start takes up the recovery before Room opens the file again.
    private fun finishAtNextStart(path: String) {
        notices.clear(path)
        files.writeText(unfinishedRecoveryMarker(path), "")
    }

    private fun unfinishedRecoveryMarker(path: String): String = "$path.recover"

    // SQLite opens a file with a damaged page and fails only at the read that meets it. Without the marker
    // the next start would open the same file and end in the same crash.
    fun repairAfterCrash(
        path: String,
        crash: Throwable,
    ) {
        if (crash.isDatabaseDamage()) finishAtNextStart(path)
    }

    // Only a file that SQLite calls damaged, or one without a single table this app knows, may give
    // way to an empty database. Anything else still holds data that a later start can read.
    private fun mayStartEmpty(inventory: SchemaInventory): Boolean =
        !inventory.integrityOk ||
            schema.contract.required.none { (table, columns) ->
                inventory.tables[table]?.containsAll(columns) == true
            }

    private fun salvageFailure(
        inventory: SchemaInventory,
        plan: CompatibilityPlan,
        backupPath: String,
        cause: Throwable? = null,
    ): DatabaseConversionBlockedException =
        DatabaseConversionBlockedException(
            sourceVersion = inventory.userVersion,
            plan = plan,
            reason = DatabaseConversionBlockedException.Reason.OPEN_FAILED_AFTER_BACKUP,
            backupPath = backupPath,
            cause = cause,
        )

    private fun recreate(
        path: String,
        inventory: SchemaInventory,
        plan: CompatibilityPlan,
        backupPath: String,
    ): DatabaseConversionResult.Recreated {
        val recreatePlan = plan as? CompatibilityPlan.Recreate
        val result =
            DatabaseConversionResult.Recreated(
                sourceVersion = inventory.userVersion,
                backupPath = backupPath,
                reason = recreatePlan?.reason ?: CompatibilityPlan.Reason.OPEN_FAILED,
                missingTable = recreatePlan?.missingTable,
                missingColumn = recreatePlan?.missingColumn,
            )
        announce(path, result)
        files.delete(path)
        if (files.exists(path)) {
            finishAtNextStart(path)
            throw salvageFailure(inventory, plan, backupPath)
        }
        return result
    }

    // A failed backup must not fall through to a fresh database: that would destroy the only copy
    // of the data. The exception is the documented fatal startup result.
    private fun backup(
        path: String,
        sourceVersion: Int,
        plan: CompatibilityPlan,
    ): String {
        val roots = backupRoots()
        val backupPath =
            roots.firstNotNullOfOrNull { root -> files.copyBackup(path, root) }
                ?: throw DatabaseConversionBlockedException(sourceVersion, plan)
        files.pruneBackups(path, roots, latest = backupPath)
        return backupPath
    }
}
