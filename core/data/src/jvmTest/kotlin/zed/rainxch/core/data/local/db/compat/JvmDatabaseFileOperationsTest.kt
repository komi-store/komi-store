package zed.rainxch.core.data.local.db.compat

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JvmDatabaseFileOperationsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val operations = LocalDatabaseFileOperations()

    @Test
    fun the_backup_keeps_the_database_and_its_sidecars_under_the_given_root() {
        val databaseFile = File(tmp.newFolder("databases"), "github_store.db").also { it.writeText("db") }
        File("${databaseFile.path}-wal").writeText("wal")
        File("${databaseFile.path}-shm").writeText("shm")
        val backupRoot = File(tmp.root, "app-backups")

        val backup = operations.copyBackup(databaseFile.path, backupRoot.path)

        val backupDir = File(assertNotNull(backup))
        assertEquals(backupRoot.path, backupDir.parentFile.path)
        assertTrue(backupDir.name.startsWith("github_store-"))
        assertEquals("db", File(backupDir, "github_store.db").readText())
        assertEquals("wal", File(backupDir, "github_store.db-wal").readText())
        assertEquals("shm", File(backupDir, "github_store.db-shm").readText())
        assertTrue(databaseFile.exists())
        assertFalse(File(databaseFile.parentFile, BACKUP_DIRECTORY_NAME).exists())
    }

    @Test
    fun an_existing_backup_directory_is_reused_not_treated_as_failure() {
        val databaseFile = File(tmp.newFolder("databases"), "github_store.db").also { it.writeText("db") }
        val backupRoot = File(tmp.root, "app-backups")
        File(backupRoot, "github_store-123").mkdirs()
        val fixedClock = LocalDatabaseFileOperations(now = { 123L })

        val backup = fixedClock.copyBackup(databaseFile.path, backupRoot.path)

        assertNotNull(backup)
        assertEquals("db", File(backup, "github_store.db").readText())
    }

    @Test
    fun two_backups_at_the_same_timestamp_keep_both_copies() {
        val databaseFile = File(tmp.newFolder("databases"), "github_store.db").also { it.writeText("first") }
        val backupRoot = File(tmp.root, "app-backups")
        val fixedClock = LocalDatabaseFileOperations(now = { 123L })

        val first = assertNotNull(fixedClock.copyBackup(databaseFile.path, backupRoot.path))
        databaseFile.writeText("second")
        val second = assertNotNull(fixedClock.copyBackup(databaseFile.path, backupRoot.path))

        assertNotEquals(first, second)
        assertEquals("first", File(first, "github_store.db").readText())
        assertEquals("second", File(second, "github_store.db").readText())
    }

    @Test
    fun an_unchanged_database_is_not_copied_again() {
        val databaseFile = File(tmp.newFolder("databases"), "github_store.db").also { it.writeText("same") }
        val wal = File("${databaseFile.path}-wal").also { it.writeText("wal") }
        val backupRoot = File(tmp.root, "app-backups")
        var time = 1L
        val operations = LocalDatabaseFileOperations(now = { time++ })

        val first = operations.copyBackup(databaseFile.path, backupRoot.path)
        val second = operations.copyBackup(databaseFile.path, backupRoot.path)
        wal.writeText("new")
        val third = assertNotNull(operations.copyBackup(databaseFile.path, backupRoot.path))

        assertEquals(assertNotNull(first), second)
        assertNotEquals(first, third)
        assertEquals("new", File(third, "github_store.db-wal").readText())
    }

    @Test
    fun only_the_newest_two_backups_are_kept_across_all_folders() {
        val databaseFile = File(tmp.newFolder("databases"), "github_store.db").also { it.writeText("db") }
        val external = tmp.newFolder("external")
        val internal = tmp.newFolder("internal")
        listOf(File(external, "github_store-100"), File(internal, "github_store-200"), File(external, "github_store-300"))
            .forEach { copy -> copy.mkdirs() }
        val foreign = File(external, "github_store-notes").also { it.mkdirs() }
        val latest = File(internal, "github_store-250").also { it.mkdirs() }

        operations.pruneBackups(databaseFile.path, listOf(external.path, internal.path), latest.path)

        assertTrue(latest.exists())
        assertTrue(foreign.exists())
        assertEquals(setOf("github_store-300", "github_store-notes"), external.list()?.toSet())
        assertEquals(setOf("github_store-250"), internal.list()?.toSet())
    }

    @Test
    fun delete_removes_the_database_and_its_sidecars() {
        val databaseFile = File(tmp.root, "github_store.db").also { it.writeText("db") }
        val wal = File("${databaseFile.path}-wal").also { it.writeText("wal") }
        val shm = File("${databaseFile.path}-shm").also { it.writeText("shm") }

        operations.delete(databaseFile.path)

        assertFalse(databaseFile.exists())
        assertFalse(wal.exists())
        assertFalse(shm.exists())
    }

    @Test
    fun replace_swaps_the_live_database_and_removes_the_previous_copy() {
        val source = File(tmp.root, "import.db").also { it.writeText("new") }
        val target = File(tmp.root, "github_store.db").also { it.writeText("old") }

        operations.replace(source.path, target.path)

        assertEquals("new", target.readText())
        assertFalse(source.exists())
        assertFalse(File("${target.path}.previous").exists())
    }

    @Test
    fun replace_removes_stale_target_sidecars_when_the_source_has_none() {
        val source = File(tmp.root, "import.db").also { it.writeText("new") }
        val target = File(tmp.root, "github_store.db").also { it.writeText("old") }
        File("${target.path}-wal").writeText("stale wal")
        File("${target.path}-shm").writeText("stale shm")

        operations.replace(source.path, target.path)

        assertEquals("new", target.readText())
        assertFalse(File("${target.path}-wal").exists())
        assertFalse(File("${target.path}-shm").exists())
        assertFalse(File("${target.path}.previous").exists())
        assertFalse(File("${target.path}.previous-wal").exists())
        assertFalse(File("${target.path}.previous-shm").exists())
    }

    @Test
    fun replace_restores_the_previous_database_and_sidecars_when_a_sidecar_cannot_be_moved_aside() {
        val source = File(tmp.root, "import.db").also { it.writeText("new") }
        val target = File(tmp.root, "github_store.db").also { it.writeText("old") }
        File("${target.path}-wal").writeText("old wal")
        File("${target.path}-shm").writeText("old shm")
        val operations =
            LocalDatabaseFileOperations(StuckSidecarFileSystem("${target.path}-shm")) { 1L }

        assertFailsWith<IllegalStateException> {
            operations.replace(source.path, target.path)
        }

        assertEquals("old", target.readText())
        assertEquals("old wal", File("${target.path}-wal").readText())
        assertEquals("old shm", File("${target.path}-shm").readText())
        assertEquals("new", source.readText())
        assertFalse(File("${target.path}.previous").exists())
        assertFalse(File("${target.path}.previous-wal").exists())
        assertFalse(File("${target.path}.previous-shm").exists())
    }

    @Test
    fun replace_keeps_the_live_database_when_the_source_is_missing() {
        val target = File(tmp.root, "github_store.db").also { it.writeText("old") }

        assertFailsWith<IllegalStateException> {
            operations.replace(File(tmp.root, "missing.db").path, target.path)
        }

        assertEquals("old", target.readText())
    }

    @Test
    fun an_interrupted_swap_gets_its_database_back_with_the_wal_that_was_not_moved_yet() {
        val live = File(tmp.root, "github_store.db")
        File("${live.path}.previous").writeText("old")
        File("${live.path}-wal").writeText("old wal")

        assertTrue(operations.restorePreviousIfOrphaned(live.path))

        assertEquals("old", live.readText())
        assertEquals("old wal", File("${live.path}-wal").readText())
        assertFalse(File("${live.path}.previous").exists())
    }

    @Test
    fun a_missing_file_has_no_backup() {
        val missing = File(tmp.root, "missing.db")

        assertNull(operations.copyBackup(missing.path, File(tmp.root, "app-backups").path))
        assertFalse(operations.exists(missing.path))
    }
}

private class StuckSidecarFileSystem(
    private val stuckPath: String,
) : LocalFileSystem {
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
    ): Boolean = if (fromPath == stuckPath) false else File(fromPath).renameTo(File(toPath))

    override fun delete(path: String): Boolean = if (path == stuckPath) false else File(path).delete()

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
        File(path).writeText(text)
    }

    override fun sameContent(
        firstPath: String,
        secondPath: String,
    ): Boolean = false
}
