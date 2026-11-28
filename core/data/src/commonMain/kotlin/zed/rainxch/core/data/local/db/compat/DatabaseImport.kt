package zed.rainxch.core.data.local.db.compat

internal sealed interface DatabaseImportOutcome {
    data class Imported(
        val copied: TableCopyResult,
    ) : DatabaseImportOutcome

    data class Failed(
        val cause: Throwable,
    ) : DatabaseImportOutcome
}

internal class DatabaseImport(
    private val targetFactory: DatabaseTargetFactory,
    private val copier: DatabaseTableCopier,
    private val files: DatabaseFileOperations,
) {
    @Suppress("TooGenericExceptionCaught")
    fun import(
        sourcePath: String,
        tables: Set<String>,
    ): DatabaseImportOutcome {
        val targetPath = "$sourcePath.import"
        return try {
            files.delete(targetPath)
            targetFactory.create(targetPath)
            val copied = copier.copy(sourcePath, targetPath, tables)
            files.replace(targetPath, sourcePath)
            DatabaseImportOutcome.Imported(copied)
        } catch (e: Exception) {
            files.delete(targetPath)
            DatabaseImportOutcome.Failed(e)
        }
    }
}
