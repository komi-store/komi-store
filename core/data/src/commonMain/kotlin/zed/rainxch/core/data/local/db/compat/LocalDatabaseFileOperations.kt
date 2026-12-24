package zed.rainxch.core.data.local.db.compat

import java.io.File
import kotlin.time.Clock

internal interface LocalFileSystem {
    fun exists(path: String): Boolean

    fun isNonEmptyFile(path: String): Boolean

    fun isDirectory(path: String): Boolean

    fun listEntries(dirPath: String): List<String>

    fun mkdirs(dirPath: String): Boolean

    fun copy(
        fromPath: String,
        toPath: String,
    )

    fun rename(
        fromPath: String,
        toPath: String,
    ): Boolean

    fun delete(path: String): Boolean

    fun deleteRecursively(path: String)

    fun childPath(
        parent: String,
        child: String,
    ): String
}

internal class LocalDatabaseFileOperations(
    private val fs: LocalFileSystem = JvmFileSystem(),
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : DatabaseFileOperations {
    override fun exists(path: String): Boolean = fs.exists(path)

    @Suppress("TooGenericExceptionCaught")
    override fun copyBackup(
        path: String,
        backupRoot: String,
    ): String? {
        if (!fs.exists(path)) return null
        val baseName = "${nameWithoutExtensionOf(path)}-${now()}"
        val backupDir = availableBackupDirectory(backupRoot, baseName)
        return try {
            if (!fs.isDirectory(backupDir) && !fs.mkdirs(backupDir)) {
                null
            } else {
                copyGroup(path, backupDir)
                backupDir
            }
        } catch (_: Exception) {
            fs.deleteRecursively(backupDir)
            null
        }
    }

    override fun delete(path: String) {
        fs.delete(path)
        DATABASE_SIDE_CAR_SUFFIXES.forEach { suffix -> fs.delete("$path$suffix") }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun replace(
        fromPath: String,
        toPath: String,
    ) {
        if (!fs.isNonEmptyFile(fromPath)) {
            error("Could not replace the database: source is missing or empty")
        }
        val previous = "$toPath.previous"
        delete(previous)
        if (fs.exists(toPath) && !fs.rename(toPath, previous)) {
            error("Could not preserve the current database before replace")
        }

        try {
            DATABASE_SIDE_CAR_SUFFIXES.forEach { suffix ->
                preserveSidecar("$toPath$suffix", "$previous$suffix")
            }
            move(fromPath, toPath)
            DATABASE_SIDE_CAR_SUFFIXES.forEach { suffix ->
                if (fs.exists("$fromPath$suffix")) {
                    move("$fromPath$suffix", "$toPath$suffix")
                } else {
                    fs.delete("$toPath$suffix")
                }
            }
            delete(previous)
        } catch (e: Exception) {
            delete(toPath)
            if (fs.exists(previous)) move(previous, toPath)
            DATABASE_SIDE_CAR_SUFFIXES.forEach { suffix ->
                if (fs.exists("$previous$suffix")) move("$previous$suffix", "$toPath$suffix")
            }
            throw IllegalStateException("Could not replace the imported database", e)
        }
    }

    // A backup directory that already holds files is never overwritten: a second backup taken in
    // the same millisecond gets a numbered directory. An empty leftover directory is reused.
    private fun availableBackupDirectory(
        backupRoot: String,
        baseName: String,
    ): String {
        var candidate = fs.childPath(backupRoot, baseName)
        var attempt = 0
        while (fs.isDirectory(candidate) && fs.listEntries(candidate).isNotEmpty()) {
            attempt += 1
            candidate = fs.childPath(backupRoot, "$baseName-$attempt")
        }
        return candidate
    }

    // The WAL sidecars carry pages the main file does not have yet, so the whole set is copied
    // together.
    private fun copyGroup(
        sourcePath: String,
        targetDir: String,
    ) {
        val name = fileNameOf(sourcePath)
        fs.copy(sourcePath, fs.childPath(targetDir, name))
        DATABASE_SIDE_CAR_SUFFIXES.forEach { suffix ->
            if (fs.exists("$sourcePath$suffix")) {
                fs.copy("$sourcePath$suffix", fs.childPath(targetDir, "$name$suffix"))
            }
        }
    }

    private fun preserveSidecar(
        targetSidecar: String,
        preservedSidecar: String,
    ) {
        if (!fs.exists(targetSidecar)) return
        if (!fs.rename(targetSidecar, preservedSidecar)) {
            fs.copy(targetSidecar, preservedSidecar)
            fs.delete(targetSidecar)
        }
        if (fs.exists(targetSidecar)) {
            error("Could not move the current database sidecars aside")
        }
    }

    private fun move(
        fromPath: String,
        toPath: String,
    ) {
        if (!fs.rename(fromPath, toPath)) {
            fs.copy(fromPath, toPath)
            fs.delete(fromPath)
        }
    }
}

private fun fileNameOf(path: String): String = path.substringAfterLast('/').substringAfterLast('\\')

private fun nameWithoutExtensionOf(path: String): String = fileNameOf(path).substringBeforeLast('.')

private class JvmFileSystem : LocalFileSystem {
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
