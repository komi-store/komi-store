package zed.rainxch.core.data.local.db.compat

internal data class SchemaInventory(
    val userVersion: Int,
    val tables: Map<String, Set<String>>,
    val integrityOk: Boolean = true,
    val unreadable: Boolean = false,
)

internal data class TableContract(
    val required: Map<String, Set<String>>,
    val optional: Map<String, Set<String>> = emptyMap(),
)

internal sealed interface CompatibilityPlan {
    data object CreateFresh : CompatibilityPlan

    data object NoConversion : CompatibilityPlan

    data object UpgradeFromOlder : CompatibilityPlan

    data object Unreadable : CompatibilityPlan

    data class SalvageFromNewer(
        val sourceVersion: Int,
        val tables: Set<String>,
        val droppedTables: Set<String>,
    ) : CompatibilityPlan

    data class Recreate(
        val reason: Reason,
        val missingTable: String? = null,
        val missingColumn: String? = null,
    ) : CompatibilityPlan

    enum class Reason {
        CORRUPT,
        MISSING_REQUIRED_TABLE,
        MISSING_REQUIRED_COLUMN,
        UNREADABLE_VERSION,
        UNVERSIONED,
        OPEN_FAILED,
    }
}

internal object CompatibilityPlanner {
    fun plan(
        inventory: SchemaInventory,
        targetVersion: Int,
        contract: TableContract,
        roomMigratableVersions: Set<Int>? = null,
    ): CompatibilityPlan {
        val missingRequired = missingRequired(inventory, contract)
        return when {
            inventory.unreadable -> {
                CompatibilityPlan.Unreadable
            }

            !inventory.integrityOk -> {
                CompatibilityPlan.Recreate(CompatibilityPlan.Reason.CORRUPT)
            }

            inventory.userVersion < 0 -> {
                CompatibilityPlan.Recreate(CompatibilityPlan.Reason.UNREADABLE_VERSION)
            }

            inventory.userVersion == 0 && inventory.tables.isEmpty() -> {
                CompatibilityPlan.CreateFresh
            }

            inventory.userVersion == 0 -> {
                CompatibilityPlan.Recreate(CompatibilityPlan.Reason.UNVERSIONED)
            }

            inventory.userVersion < targetVersion -> {
                upgradeFromOlderPlan(inventory, contract, missingRequired, roomMigratableVersions)
            }

            inventory.userVersion == targetVersion -> {
                missingRequired?.toRecreate() ?: CompatibilityPlan.NoConversion
            }

            else -> {
                missingRequired?.toRecreate() ?: salvageFromNewerPlan(inventory, contract)
            }
        }
    }

    private fun upgradeFromOlderPlan(
        inventory: SchemaInventory,
        contract: TableContract,
        missingRequired: MissingRequired?,
        roomMigratableVersions: Set<Int>?,
    ): CompatibilityPlan =
        if (roomMigratableVersions == null || inventory.userVersion in roomMigratableVersions) {
            CompatibilityPlan.UpgradeFromOlder
        } else {
            missingRequired?.toRecreate() ?: salvageFromNewerPlan(inventory, contract)
        }

    private fun missingRequired(
        inventory: SchemaInventory,
        contract: TableContract,
    ): MissingRequired? =
        contract.required.entries
            .firstOrNull { (table, columns) ->
                val actual = inventory.tables[table] ?: return@firstOrNull true
                !actual.containsAll(columns)
            }?.let { (table, columns) ->
                val actual = inventory.tables[table]
                if (actual == null) {
                    MissingRequired(table = table, column = null)
                } else {
                    MissingRequired(table = table, column = columns.firstOrNull { it !in actual })
                }
            }

    private fun MissingRequired.toRecreate(): CompatibilityPlan.Recreate =
        if (column == null) {
            CompatibilityPlan.Recreate(
                reason = CompatibilityPlan.Reason.MISSING_REQUIRED_TABLE,
                missingTable = table,
            )
        } else {
            CompatibilityPlan.Recreate(
                reason = CompatibilityPlan.Reason.MISSING_REQUIRED_COLUMN,
                missingTable = table,
                missingColumn = column,
            )
        }

    private fun salvageFromNewerPlan(
        inventory: SchemaInventory,
        contract: TableContract,
    ): CompatibilityPlan {
        val dropped =
            contract.optional
                .filter { (table, columns) ->
                    inventory.tables[table]?.containsAll(columns) != true
                }.keys

        return CompatibilityPlan.SalvageFromNewer(
            sourceVersion = inventory.userVersion,
            tables = inventory.tables.keys.intersect(contract.required.keys + contract.optional.keys) - dropped,
            droppedTables = dropped,
        )
    }

    private data class MissingRequired(
        val table: String,
        val column: String?,
    )
}
