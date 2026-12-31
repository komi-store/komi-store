package zed.rainxch.core.data.local.db.compat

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
        val incomplete =
            plan.copiedTables
                .zip(plan.statements)
                .filterNot { (table, statement) -> copyTable(connection, table, statement) }
                .map { (table, _) -> table }
        return TableCopyResult(
            copiedTables = plan.copiedTables - incomplete.toSet(),
            skippedTables = plan.skippedTables + incomplete,
            filledTables = plan.copiedTables.filterTo(mutableSetOf()) { table -> connection.hasRows(table) },
        )
    }

    // Every statement commits on its own: after a damaged page SQLite refuses each further write in the same
    // transaction, and what is damaged must not cost what can be read.
    private fun copyTable(
        connection: SqlConnection,
        table: String,
        statement: String,
    ): Boolean {
        if (succeeds { connection.execute(statement) }) return true
        connection.execute(DatabaseSql.BEGIN_TRANSACTION)
        val stretches = connection.readableRowIds(table)
        val _ = runCatching { connection.execute(DatabaseSql.ROLLBACK_TRANSACTION) }
        stretches.forEach { rowIds -> copyRows(connection, statement, rowIds) }
        return false
    }

    // The content of a long row lies on pages of its own, so a listed row can still be unreadable.
    private fun copyRows(
        connection: SqlConnection,
        statement: String,
        rowIds: List<Long>,
    ) {
        val isCopied = succeeds { connection.execute(DatabaseSql.onlyRows(statement, rowIds)) }
        if (isCopied || rowIds.size == 1) return
        rowIds.chunked((rowIds.size + 1) / 2).forEach { half -> copyRows(connection, statement, half) }
    }
}
