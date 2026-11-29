package zed.rainxch.core.data.local.db.compat

import java.io.File

internal class AndroidDatabaseFileOperations(
    now: () -> Long = System::currentTimeMillis,
) : DatabaseFileOperations by LocalDatabaseFileOperations(AndroidFileSystem(), now)

private class AndroidFileSystem : LocalFileSystem {
    override fun exists(path: String): Boolean = File(path).exists()

    override fun isNonEmptyFile(path: String): Boolean = File(path).let { file -> file.isFile && file.length() > 0L }

    override fun isDirectory(path: String): Boolean = File(path).isDirectory

    override fun listEntries(dirPath: String): List<String> = File(dirPath).list()?.toList().orEmpty()

    override fun mkdirs(dirPath: String): Boolean = File(dirPath).mkdirs()

    override fun copy(
        fromPath: String,
        toPath: String,
    ) {
        File(fromPath).copyTo(File(toPath), overwrite = true)
    }

    override fun rename(
        fromPath: String,
        toPath: String,
    ): Boolean = File(fromPath).renameTo(File(toPath))

    override fun delete(path: String): Boolean = File(path).delete()

    override fun deleteRecursively(path: String) {
        File(path).deleteRecursively()
    }

    override fun childPath(
        parent: String,
        child: String,
    ): String = File(parent, child).path
}
