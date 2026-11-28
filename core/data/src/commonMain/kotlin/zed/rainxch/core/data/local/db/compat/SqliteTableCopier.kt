package zed.rainxch.core.data.local.db.compat

internal class SqliteTableCopier(
    private val openConnection: (String) -> SqlConnection,
) : DatabaseTableCopier {
    @Suppress("TooGenericExceptionCaught")
    override fun copy(
        sourcePath: String,
        targetPath: String,
        tables: Set<String>,
    ): TableCopyResult =
        openConnection(targetPath).useConnection { connection ->
            connection.execute(DatabaseSql.attach(sourcePath))
            try {
                connection.execute(DatabaseSql.BEGIN_TRANSACTION)
                val result =
                    try {
                        copyTables(connection, tables)
                    } catch (e: Exception) {
                        connection.execute(DatabaseSql.ROLLBACK_TRANSACTION)
                        throw e
                    }
                connection.execute(DatabaseSql.COMMIT_TRANSACTION)
                result
            } finally {
                connection.execute(DatabaseSql.detach())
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
        plan.statements.forEach(connection::execute)
        return TableCopyResult(plan.copiedTables, plan.skippedTables)
    }
}
