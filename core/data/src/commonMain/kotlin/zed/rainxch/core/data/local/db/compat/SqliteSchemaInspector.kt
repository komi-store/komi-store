package zed.rainxch.core.data.local.db.compat

internal class SqliteSchemaInspector(
    private val openReadOnly: (String) -> SqlConnection,
    private val openReadWrite: (String) -> SqlConnection = openReadOnly,
) : DatabaseFileInspector {
    override fun probe(path: String): DatabaseProbe =
        try {
            openReadOnly(path).useConnection { connection ->
                DatabaseProbe.Version(connection.readUserVersion())
            }
        } catch (_: Exception) {
            DatabaseProbe.Unreadable
        }

    override fun inspect(path: String): SchemaInventory =
        try {
            openReadOnly(path).useConnection { connection -> connection.readInventory() }
        } catch (_: Exception) {
            SchemaInventory(
                userVersion = 0,
                tables = emptyMap(),
                integrityOk = false,
                unreadable = true,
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
            integrityOk = readIntegrity(),
        )

    private fun SqlConnection.readUserVersion(): Int =
        query(DatabaseSql.USER_VERSION) { rows ->
            if (rows.step()) rows.int(0) else 0
        }

    private fun SqlConnection.readIntegrity(): Boolean =
        query(DatabaseSql.INTEGRITY_CHECK) { rows ->
            rows.step() && rows.text(0) == "ok"
        }

    private fun SqlConnection.readTables(): Map<String, Set<String>> {
        val names =
            query(DatabaseSql.TABLE_NAMES) { rows ->
                buildList {
                    while (rows.step()) add(rows.text(0))
                }
            }
        return names.associateWith { table -> columnsOf(TARGET_SCHEMA, table) }
    }
}
