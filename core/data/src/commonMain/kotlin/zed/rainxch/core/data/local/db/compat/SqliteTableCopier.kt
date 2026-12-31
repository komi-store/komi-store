package zed.rainxch.core.data.local.db.compat

@Suppress("TooGenericExceptionCaught")
internal class SqliteTableCopier(
    private val openConnection: (String) -> SqlConnection,
) : DatabaseTableCopier {
    override fun copy(
        sourcePath: String,
        targetPath: String,
        tables: Set<String>,
    ): TableCopyResult =
        openConnection(targetPath).useConnection { connection ->
            connection.execute(DatabaseSql.TOLERATE_DAMAGE)
            connection.execute(DatabaseSql.attach(sourcePath))
            try {
                copyTables(connection, tables)
            } finally {
                val _ = runCatching { connection.execute(DatabaseSql.detach()) }
            }
        }

    private fun copyTables(
        connection: SqlConnection,
        tables: Set<String>,
    ): TableCopyResult {
        val plan =
            TableCopyPlanner.plan(
                tables = tables,
                targetColumns = tables.associateWith { table -> connection.columnsOf(TARGET_SCHEMA, table) },
                sourceColumns = tables.associateWith { table -> connection.columnsOf(SOURCE_SCHEMA, table) },
            )
        val unreadable =
            plan.copiedTables
                .zip(plan.statements)
                .filterNot { (_, statement) -> copyTable(connection, statement) }
                .map { (table, _) -> table }
        return TableCopyResult(plan.copiedTables - unreadable.toSet(), plan.skippedTables + unreadable)
    }

    // One transaction per table: after a damaged page SQLite refuses every further write in the same
    // transaction, and a damaged table must not cost the readable ones.
    private fun copyTable(
        connection: SqlConnection,
        statement: String,
    ): Boolean {
        connection.execute(DatabaseSql.BEGIN_TRANSACTION)
        return try {
            connection.execute(statement)
            connection.execute(DatabaseSql.COMMIT_TRANSACTION)
            true
        } catch (failure: Exception) {
            val _ = runCatching { connection.execute(DatabaseSql.ROLLBACK_TRANSACTION) }
            if (failure.isStorageFailure()) throw failure
            false
        }
    }
}
