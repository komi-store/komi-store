package zed.rainxch.core.data.local.db.compat

internal const val BACKUP_DIRECTORY_NAME = "backups"

internal interface DatabaseFileOperations {
    fun exists(path: String): Boolean

    fun fileLength(path: String): Long = if (exists(path)) 1L else 0L

    fun copyBackup(
        path: String,
        backupRoot: String,
    ): String?

    fun pruneBackups(
        path: String,
        backupRoots: List<String>,
        latest: String,
    ) = Unit

    fun delete(path: String)

    fun replace(
        fromPath: String,
        toPath: String,
    )

    fun restorePreviousIfOrphaned(path: String): Boolean = false

    fun readText(path: String): String? = null

    fun writeText(
        path: String,
        text: String,
    ) = Unit
}

internal fun DatabaseFileOperations.isNonEmptyFile(path: String): Boolean = fileLength(path) > 0L

internal fun DatabaseFileOperations.hasNonEmptyRecoverySidecar(path: String): Boolean =
    DATABASE_RECOVERY_SIDECAR_SUFFIXES.any { suffix -> isNonEmptyFile("$path$suffix") }

internal val DATABASE_RECOVERY_SIDECAR_SUFFIXES = listOf("-wal", "-journal")
internal val DATABASE_SIDE_CAR_SUFFIXES = listOf("-wal", "-shm", "-journal")
