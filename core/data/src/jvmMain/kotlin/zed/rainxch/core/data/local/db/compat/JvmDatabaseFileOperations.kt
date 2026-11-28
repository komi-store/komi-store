package zed.rainxch.core.data.local.db.compat

import java.io.File

internal class JvmDatabaseFileOperations(
    private val now: () -> Long = System::currentTimeMillis,
) : DatabaseFileOperations {
    override fun exists(path: String): Boolean = File(path).exists()

    @Suppress("TooGenericExceptionCaught")
    override fun copyBackup(
        path: String,
        backupRoot: String,
    ): String? {
        val source = File(path)
        return if (!source.exists()) {
            null
        } else {
            val backupDir = File(backupRoot, "${source.nameWithoutExtension}-${now()}")
            try {
                if (backupDir.isDirectory || backupDir.mkdirs()) {
                    copyGroup(source, backupDir)
                    backupDir.path
                } else {
                    null
                }
            } catch (_: Exception) {
                backupDir.deleteRecursively()
                null
            }
        }
    }

    // The WAL sidecars carry pages the main file does not have yet, so the whole set is copied
    // together.
    private fun copyGroup(
        source: File,
        backupDir: File,
    ) {
        source.copyTo(File(backupDir, source.name), overwrite = true)
        DATABASE_SIDE_CAR_SUFFIXES.forEach { suffix ->
            val sidecar = File("${source.path}$suffix")
            if (sidecar.exists()) {
                sidecar.copyTo(File(backupDir, "${source.name}$suffix"), overwrite = true)
            }
        }
    }

    override fun delete(path: String) {
        File(path).delete()
        DATABASE_SIDE_CAR_SUFFIXES.forEach { suffix -> File("$path$suffix").delete() }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun replace(
        fromPath: String,
        toPath: String,
    ) {
        val source = File(fromPath)
        if (!source.isFile || source.length() == 0L) {
            error("Could not replace the database: source is missing or empty")
        }
        val target = File(toPath)
        val previous = File("$toPath.previous")
        delete(previous.path)
        if (target.exists() && !target.renameTo(previous)) {
            error("Could not preserve the current database before replace")
        }
        DATABASE_SIDE_CAR_SUFFIXES.forEach { suffix ->
            val sidecar = File("$toPath$suffix")
            if (sidecar.exists()) {
                sidecar.renameTo(File("${previous.path}$suffix"))
            }
        }

        try {
            if (!source.renameTo(target)) {
                source.copyTo(target, overwrite = true)
                source.delete()
            }
            DATABASE_SIDE_CAR_SUFFIXES.forEach { suffix ->
                val sidecar = File("$fromPath$suffix")
                if (sidecar.exists()) {
                    sidecar.copyTo(File("$toPath$suffix"), overwrite = true)
                    sidecar.delete()
                }
            }
            delete(previous.path)
        } catch (e: Exception) {
            delete(toPath)
            previous.renameTo(target)
            DATABASE_SIDE_CAR_SUFFIXES.forEach { suffix ->
                File("${previous.path}$suffix").renameTo(File("$toPath$suffix"))
            }
            throw IllegalStateException("Could not replace the imported database", e)
        }
    }
}
