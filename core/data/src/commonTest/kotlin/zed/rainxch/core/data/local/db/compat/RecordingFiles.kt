package zed.rainxch.core.data.local.db.compat

internal const val TEST_DATABASE = "/data/github_store.db"
internal const val TEST_BACKUP_ROOT = "/data/backups"
internal const val TEST_BACKUP = "$TEST_BACKUP_ROOT/github_store-1"

internal class RecordingFiles(
    private val exists: Boolean = true,
    private val backupResult: String? = TEST_BACKUP,
    private val failingBackupRoots: Set<String> = emptySet(),
    var isLocked: Boolean = false,
) : DatabaseFileOperations {
    val events = mutableListOf<String>()
    private val deleted = mutableSetOf<String>()
    private val texts = mutableMapOf<String, String>()

    override fun exists(path: String): Boolean = exists && path !in deleted

    override fun copyBackup(
        path: String,
        backupRoot: String,
    ): String? {
        events += "backup:$path->$backupRoot"
        return backupResult.takeIf { backupRoot !in failingBackupRoots }
    }

    override fun delete(path: String) {
        events += "delete:$path"
        if (isLocked && path == TEST_DATABASE) return
        deleted += path
        texts.remove(path)
    }

    override fun replace(
        fromPath: String,
        toPath: String,
    ) {
        events += "replace:$fromPath->$toPath"
        if (isLocked) error("the live database is locked")
        deleted -= toPath
    }

    override fun readText(path: String): String? = texts[path]

    override fun writeText(
        path: String,
        text: String,
    ) {
        texts[path] = text
    }
}
