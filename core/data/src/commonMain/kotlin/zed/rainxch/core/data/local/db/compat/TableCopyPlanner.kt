package zed.rainxch.core.data.local.db.compat

internal data class TableCopyPlan(
    val statements: List<String>,
    val copiedTables: Set<String>,
    val skippedTables: Set<String>,
)

internal object TableCopyPlanner {
    fun plan(
        tables: Set<String>,
        targetColumns: Map<String, Set<String>>,
        sourceColumns: Map<String, Set<String>>,
    ): TableCopyPlan {
        val copied = linkedSetOf<String>()
        val skipped = linkedSetOf<String>()
        val statements = mutableListOf<String>()

        tables.forEach { table ->
            val shared = targetColumns[table].orEmpty().intersect(sourceColumns[table].orEmpty())
            if (shared.isEmpty()) {
                skipped += table
            } else {
                copied += table
                statements += DatabaseSql.insertFrom(table, shared.toList())
            }
        }

        return TableCopyPlan(statements, copied, skipped)
    }
}
