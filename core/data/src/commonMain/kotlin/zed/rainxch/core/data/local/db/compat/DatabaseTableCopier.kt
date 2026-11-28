package zed.rainxch.core.data.local.db.compat

internal data class TableCopyResult(
    val copiedTables: Set<String>,
    val skippedTables: Set<String>,
)

internal fun interface DatabaseTableCopier {
    fun copy(
        sourcePath: String,
        targetPath: String,
        tables: Set<String>,
    ): TableCopyResult
}
