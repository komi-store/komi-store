package zed.rainxch.core.data.local.db.compat

@Suppress("TooGenericExceptionCaught")
internal class SqliteSchemaInspector(
    private val openReadOnly: (String) -> SqlConnection,
    private val openReadWrite: (String) -> SqlConnection = openReadOnly,
) : DatabaseFileInspector {
    override fun probe(path: String): DatabaseProbe =
        try {
            openReadOnly(path).useConnection { connection ->
                DatabaseProbe.Version(connection.readUserVersion())
            }
        } catch (failure: Exception) {
            if (failure.isDatabaseDamage()) DatabaseProbe.Damaged else DatabaseProbe.Unreadable
        }

    override fun inspect(path: String): SchemaInventory =
        try {
            openReadOnly(path).useConnection { connection ->
                connection.execute(DatabaseSql.TOLERATE_DAMAGE)
                connection.readInventory()
            }
        } catch (failure: Exception) {
            SchemaInventory(
                userVersion = 0,
                tables = emptyMap(),
                integrityOk = false,
                unreadable = !failure.isDatabaseDamage(),
            )
        }

    override fun repairReadWrite(path: String) {
        openReadWrite(path).useConnection { connection ->
            val _ = connection.readUserVersion()
        }
    }

    private fun SqlConnection.readInventory(): SchemaInventory =
        SchemaInventory(
            userVersion = readUserVersion(),
            tables = readTables(),
            integrityOk = unlessDamaged(false) { readIntegrity() },
        )

    private fun <T> unlessDamaged(
        fallback: T,
        read: () -> T,
    ): T =
        try {
            read()
        } catch (failure: Exception) {
            if (failure.isDatabaseDamage()) fallback else throw failure
        }

    private fun SqlConnection.readUserVersion(): Int =
        query(DatabaseSql.USER_VERSION) { rows ->
            if (rows.step()) rows.int(0) else 0
        }

    private fun SqlConnection.readIntegrity(): Boolean =
        query(DatabaseSql.INTEGRITY_CHECK) { rows ->
            rows.step() && rows.text(0) == "ok"
        }

    private fun SqlConnection.readTables(): Map<String, Set<String>> {
        val names = mutableListOf<String>()
        // The table list has pages of its own. SQLite still knows the tables in front of a damaged one.
        unlessDamaged(Unit) {
            query(DatabaseSql.TABLE_NAMES) { rows ->
                while (rows.step()) names += rows.text(0)
            }
        }
        return names.associateWith { table -> columnsOf(TARGET_SCHEMA, table) }
    }
}
