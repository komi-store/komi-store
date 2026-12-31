package zed.rainxch.core.data.local.db.compat

internal sealed interface DatabaseSalvageOutcome {
    data class Salvaged(
        val copied: TableCopyResult,
    ) : DatabaseSalvageOutcome

    data object NothingCopied : DatabaseSalvageOutcome

    data class Failed(
        val cause: Throwable,
    ) : DatabaseSalvageOutcome
}

internal class DatabaseSalvage(
    private val targetFactory: DatabaseTargetFactory,
    private val copier: DatabaseTableCopier,
    private val files: DatabaseFileOperations,
) {
    @Suppress("TooGenericExceptionCaught")
    fun salvage(
        sourcePath: String,
        tables: Set<String>,
    ): DatabaseSalvageOutcome {
        if (tables.isEmpty()) return DatabaseSalvageOutcome.NothingCopied
        val targetPath = "$sourcePath.import"
        return try {
            files.delete(targetPath)
            targetFactory.create(targetPath)
            val copied = copier.copy(sourcePath, targetPath, tables)
            if (copied.copiedTables.isEmpty()) {
                files.delete(targetPath)
                DatabaseSalvageOutcome.NothingCopied
            } else {
                files.replace(targetPath, sourcePath)
                DatabaseSalvageOutcome.Salvaged(copied)
            }
        } catch (e: Exception) {
            files.delete(targetPath)
            DatabaseSalvageOutcome.Failed(e)
        }
    }
}
