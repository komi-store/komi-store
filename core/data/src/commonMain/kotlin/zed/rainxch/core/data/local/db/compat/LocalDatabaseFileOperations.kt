package zed.rainxch.core.data.local.db.compat

import java.io.File
import java.io.FileOutputStream
import kotlin.time.Clock

@Suppress("TooManyFunctions")
internal interface LocalFileSystem {
    fun exists(path: String): Boolean

    fun fileLength(path: String): Long = if (isNonEmptyFile(path)) 1L else 0L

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

    fun readText(path: String): String

    fun writeText(
        path: String,
        text: String,
    )

    fun sameContent(
        firstPath: String,
        secondPath: String,
    ): Boolean
}

@Suppress("TooManyFunctions")
internal class LocalDatabaseFileOperations(
    private val fs: LocalFileSystem = JvmFileSystem(),
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : DatabaseFileOperations {
    override fun exists(path: String): Boolean = fs.exists(path)

    override fun fileLength(path: String): Long = fs.fileLength(path)

    override fun copyBackup(
        path: String,
        backupRoot: String,
    ): String? {
        if (!fs.exists(path)) return null
        return identicalBackup(path, backupRoot) ?: newBackup(path, backupRoot)
    }

    // A start that fails like the one before must not add one more copy of the same database.
    private fun identicalBackup(
        path: String,
        backupRoot: String,
    ): String? =
        backupDirectories(path, backupRoot).firstOrNull { directory ->
            val copy = fs.childPath(directory, fileNameOf(path))
            runCatching {
                fs.sameContent(path, copy) &&
                    DATABASE_RECOVERY_SIDECAR_SUFFIXES.all { suffix -> fs.sameContent("$path$suffix", "$copy$suffix") }
            }.getOrDefault(false)
        }

    private fun backupDirectories(
        path: String,
        backupRoot: String,
    ): List<String> {
        val backupName = Regex("${Regex.escape(nameWithoutExtensionOf(path))}-\\d+(-\\d+)?")
        return fs
            .listEntries(backupRoot)
            .filter { entry -> backupName.matches(entry) }
            .map { entry -> fs.childPath(backupRoot, entry) }
    }

    override fun pruneBackups(
        path: String,
        backupRoots: List<String>,
        latest: String,
    ) {
        backupRoots
            .flatMap { root -> backupDirectories(path, root) }
            .filter { directory -> directory != latest }
            .sortedByDescending(::fileNameOf)
            .drop(KEPT_BACKUPS - 1)
            .forEach(fs::deleteRecursively)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun newBackup(
        path: String,
        backupRoot: String,
    ): String? {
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
        if (isDetachedNonEmptyRecoverySidecar(path)) {
            error("Refusing to delete non-empty SQLite recovery sidecar detached from its primary database: $path")
        }
        val primaryExisted = fs.exists(path)
        if (primaryExisted) {
            val _ = fs.delete(path)
            if (fs.exists(path)) {
                // Never delete a non-empty -journal or -wal while its primary database file remains.
                return
            }
        } else if (hasNonEmptyRecoverySidecar(path)) {
            // Do not orphan-delete non-empty -journal/-wal files without a live primary file.
            return
        }
        DATABASE_SIDE_CAR_SUFFIXES.forEach { suffix ->
            val _ = fs.delete("$path$suffix")
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun restorePreviousIfOrphaned(path: String): Boolean {
        val previous = "$path.previous"
        if (fs.exists(path) || !fs.exists(previous)) return false
        return try {
            movePreviousBack(previous, path)
            fs.exists(path)
        } catch (_: Exception) {
            false
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun replace(
        fromPath: String,
        toPath: String,
    ) {
        if (!fs.isNonEmptyFile(fromPath)) {
            error("Could not replace the database: source is missing or empty")
        }
        if (!fs.exists(toPath) && hasNonEmptyRecoverySidecar(toPath)) {
            error("Refusing to replace database while non-empty recovery sidecars exist without primary file: $toPath")
        }
        val previous = "$toPath.previous"
        if (fs.exists(toPath)) {
            delete(previous)
            if (!fs.rename(toPath, previous)) {
                error("Could not preserve the current database before replace")
            }
        }

        try {
            if (!fs.exists(toPath)) {
                DATABASE_SIDE_CAR_SUFFIXES.forEach { suffix ->
                    preserveSidecar("$toPath$suffix", "$previous$suffix")
                }
            }
            move(fromPath, toPath)
            syncSidecarsAfterMove(fromPath, toPath)
            delete(previous)
        } catch (e: Exception) {
            rollbackReplace(toPath = toPath, previous = previous)
            throw IllegalStateException("Could not replace the imported database", e)
        }
    }

    override fun readText(path: String): String? = if (fs.exists(path)) runCatching { fs.readText(path) }.getOrNull() else null

    override fun writeText(
        path: String,
        text: String,
    ) {
        val _ = runCatching { fs.writeText(path, text) }
    }

    private fun syncSidecarsAfterMove(
        fromPath: String,
        toPath: String,
    ) {
        DATABASE_SIDE_CAR_SUFFIXES.forEach { suffix ->
            val sourceSidecar = "$fromPath$suffix"
            val targetSidecar = "$toPath$suffix"
            if (fs.exists(sourceSidecar)) {
                move(sourceSidecar, targetSidecar)
            } else if (fs.exists(targetSidecar) && !isRecoverySidecarNonEmpty(targetSidecar, suffix)) {
                val _ = fs.delete(targetSidecar)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun rollbackReplace(
        toPath: String,
        previous: String,
    ) {
        if (!fs.exists(previous)) return
        val failedTarget = "$toPath.failed-replace"
        if (!clearFailedTargetForRollback(toPath, failedTarget)) return
        try {
            movePreviousBack(previous, toPath)
            delete(failedTarget)
        } catch (_: Exception) {
            // Keep .previous intact so the next startup can restore it via restorePreviousIfOrphaned.
        }
    }

    // The -wal and -journal go first: a main file in place without them would open and lose the newest
    // writes. A sidecar that still has its live name was never moved aside and belongs to this file.
    private fun movePreviousBack(
        previous: String,
        path: String,
    ) {
        val (recoverySidecars, otherSidecars) =
            DATABASE_SIDE_CAR_SUFFIXES
                .filter { suffix -> fs.exists("$previous$suffix") }
                .partition { suffix -> suffix in DATABASE_RECOVERY_SIDECAR_SUFFIXES }
        recoverySidecars.forEach { suffix -> move("$previous$suffix", "$path$suffix") }
        move(previous, path)
        otherSidecars.forEach { suffix -> move("$previous$suffix", "$path$suffix") }
    }

    private fun clearFailedTargetForRollback(
        toPath: String,
        failedTarget: String,
    ): Boolean {
        if (!fs.exists(toPath)) return true
        delete(failedTarget)
        return if (fs.rename(toPath, failedTarget)) {
            DATABASE_SIDE_CAR_SUFFIXES.forEach { suffix ->
                if (fs.exists("$toPath$suffix")) {
                    move("$toPath$suffix", "$failedTarget$suffix")
                }
            }
            true
        } else {
            delete(toPath)
            !fs.exists(toPath)
        }
    }

    private fun isDetachedNonEmptyRecoverySidecar(path: String): Boolean {
        val matchedSuffix = DATABASE_RECOVERY_SIDECAR_SUFFIXES.firstOrNull { path.endsWith(it) } ?: return false
        val primary = path.removeSuffix(matchedSuffix)
        return fs.isNonEmptyFile(path) && fs.exists(primary)
    }

    private fun isRecoverySidecarNonEmpty(
        sidecarPath: String,
        suffix: String,
    ): Boolean = suffix in DATABASE_RECOVERY_SIDECAR_SUFFIXES && fs.isNonEmptyFile(sidecarPath)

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

    // The WAL and rollback journal sidecars carry pages the main file does not have yet, so the
    // whole set is copied together.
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
            val _ = fs.delete(targetSidecar)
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
            val _ = fs.delete(fromPath)
        }
    }
}

private const val KEPT_BACKUPS = 2

private fun fileNameOf(path: String): String = path.substringAfterLast('/').substringAfterLast('\\')

private fun nameWithoutExtensionOf(path: String): String = fileNameOf(path).substringBeforeLast('.')

@Suppress("TooManyFunctions")
private class JvmFileSystem : LocalFileSystem {
    override fun exists(path: String): Boolean = File(path).exists()

    override fun fileLength(path: String): Long = File(path).let { file -> if (file.isFile) file.length() else 0L }

    override fun isNonEmptyFile(path: String): Boolean = File(path).let { file -> file.isFile && file.length() > 0L }

    override fun isDirectory(path: String): Boolean = File(path).isDirectory

    override fun listEntries(dirPath: String): List<String> = File(dirPath).list()?.toList().orEmpty()

    override fun mkdirs(dirPath: String): Boolean = File(dirPath).mkdirs()

    override fun copy(
        fromPath: String,
        toPath: String,
    ) {
        // Synced, because the live database may be removed right after its copy was written.
        FileOutputStream(toPath).use { output ->
            File(fromPath).inputStream().use { input -> input.copyTo(output) }
            output.fd.sync()
        }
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

    override fun readText(path: String): String = File(path).readText()

    override fun writeText(
        path: String,
        text: String,
    ) {
        FileOutputStream(path).use { output ->
            output.write(text.encodeToByteArray())
            output.fd.sync()
        }
    }

    override fun sameContent(
        firstPath: String,
        secondPath: String,
    ): Boolean {
        val first = File(firstPath)
        val second = File(secondPath)
        if (first.length() != second.length()) return false
        return first.length() == 0L ||
            first.inputStream().buffered().use { left ->
                second.inputStream().buffered().use { right ->
                    var byte = left.read()
                    while (byte != -1 && byte == right.read()) byte = left.read()
                    byte == -1
                }
            }
    }
}
