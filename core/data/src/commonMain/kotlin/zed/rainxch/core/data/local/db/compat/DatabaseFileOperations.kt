package zed.rainxch.core.data.local.db.compat

internal const val BACKUP_DIRECTORY_NAME = "backups"

internal interface DatabaseFileOperations {
    fun exists(path: String): Boolean

    fun copyBackup(
        path: String,
        backupRoot: String,
    ): String?

    fun delete(path: String)

    fun replace(
        fromPath: String,
        toPath: String,
    )
}

internal val DATABASE_SIDE_CAR_SUFFIXES = listOf("-wal", "-shm")
