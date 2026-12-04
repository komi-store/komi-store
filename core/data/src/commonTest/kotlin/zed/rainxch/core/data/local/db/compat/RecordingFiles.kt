package zed.rainxch.core.data.local.db.compat

internal const val TEST_DATABASE = "/data/github_store.db"
internal const val TEST_BACKUP_ROOT = "/data/backups"
internal const val TEST_BACKUP = "$TEST_BACKUP_ROOT/github_store-1"

internal class RecordingFiles(
    private val exists: Boolean = true,
    private val backupResult: String? = TEST_BACKUP,
) : DatabaseFileOperations {
    val events = mutableListOf<String>()

    override fun exists(path: String): Boolean = exists

    override fun copyBackup(
        path: String,
        backupRoot: String,
    ): String? {
        events += "backup:$path->$backupRoot"
        return backupResult
    }

    override fun delete(path: String) {
        events += "delete:$path"
    }

    override fun replace(
        fromPath: String,
        toPath: String,
    ) {
        events += "replace:$fromPath->$toPath"
    }
}
