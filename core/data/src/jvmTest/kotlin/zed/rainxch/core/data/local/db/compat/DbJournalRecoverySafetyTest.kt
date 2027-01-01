@file:Suppress("MagicNumber", "TooManyFunctions")

package zed.rainxch.core.data.local.db.compat

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DbJournalRecoverySafetyTest {
    @Test
    fun delete_never_removes_non_empty_journal_or_wal_when_primary_delete_fails() {
        val fakeFs =
            FakeLocalFileSystem(
                files =
                    linkedMapOf(
                        "/db/app.db" to byteArrayOf(1, 2, 3),
                        "/db/app.db-journal" to byteArrayOf(9, 8, 7),
                        "/db/app.db-wal" to byteArrayOf(6, 5, 4),
                    ),
                refuseDeletePaths = setOf("/db/app.db"),
            )
        val ops = LocalDatabaseFileOperations(fs = fakeFs, now = { 100L })

        ops.delete("/db/app.db")

        assertTrue(fakeFs.exists("/db/app.db"))
        assertTrue(fakeFs.isNonEmptyFile("/db/app.db-journal"), "non-empty -journal must stay when primary survives")
        assertTrue(fakeFs.isNonEmptyFile("/db/app.db-wal"), "non-empty -wal must stay when primary survives")
    }

    @Test
    fun delete_rejects_detaching_non_empty_journal_or_wal_directly_while_primary_exists() {
        val fakeFs =
            FakeLocalFileSystem(
                files =
                    linkedMapOf(
                        "/db/app.db" to byteArrayOf(1, 2, 3),
                        "/db/app.db-journal" to byteArrayOf(9, 8, 7),
                        "/db/app.db-wal" to byteArrayOf(6, 5, 4),
                    ),
            )
        val ops = LocalDatabaseFileOperations(fs = fakeFs, now = { 100L })

        assertFailsWith<IllegalStateException> { ops.delete("/db/app.db-journal") }
        assertFailsWith<IllegalStateException> { ops.delete("/db/app.db-wal") }
        assertTrue(fakeFs.isNonEmptyFile("/db/app.db-journal"))
        assertTrue(fakeFs.isNonEmptyFile("/db/app.db-wal"))
    }

    @Test
    fun replace_refuses_to_move_or_delete_orphaned_non_empty_journal_or_wal() {
        val fakeFs =
            FakeLocalFileSystem(
                files =
                    linkedMapOf(
                        "/db/app.db.import" to byteArrayOf(1, 2, 3, 4),
                        "/db/app.db-journal" to byteArrayOf(9, 8, 7),
                    ),
            )
        val ops = LocalDatabaseFileOperations(fs = fakeFs, now = { 100L })

        assertFailsWith<IllegalStateException> { ops.replace("/db/app.db.import", "/db/app.db") }
        assertTrue(fakeFs.isNonEmptyFile("/db/app.db-journal"), "non-empty -journal must remain untouched")
        assertTrue(fakeFs.isNonEmptyFile("/db/app.db.import"))
    }

    @Test
    fun copy_backup_preserves_journal_alongside_primary_and_wal() {
        val tempRoot = Files.createTempDirectory("db-journal-safety").toFile()
        try {
            val dbFile = File(tempRoot, "github_store.db").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            File(tempRoot, "github_store.db-journal").writeBytes(byteArrayOf(4, 5, 6))
            File(tempRoot, "github_store.db-wal").writeBytes(byteArrayOf(7, 8, 9))
            val backupRoot = File(tempRoot, "backups")

            val ops = LocalDatabaseFileOperations(now = { 42L })
            val backupDirPath = ops.copyBackup(dbFile.absolutePath, backupRoot.absolutePath)

            assertNotNull(backupDirPath)
            val backupDir = File(backupDirPath)
            assertTrue(File(backupDir, "github_store.db").isFile)
            assertTrue(File(backupDir, "github_store.db-journal").length() > 0L)
            assertTrue(File(backupDir, "github_store.db-wal").length() > 0L)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun conversion_replays_hot_journal_read_write_without_deleting_or_detaching_journal() {
        val fakeFs =
            FakeLocalFileSystem(
                files =
                    linkedMapOf(
                        "/db/app.db" to byteArrayOf(1, 2, 3),
                        "/db/app.db-journal" to byteArrayOf(9, 8, 7),
                    ),
            )
        val ops = LocalDatabaseFileOperations(fs = fakeFs, now = { 200L })
        var repairCalls = 0
        val inspector =
            object : DatabaseFileInspector {
                override fun probe(path: String): DatabaseProbe = DatabaseProbe.Version(DatabaseSchema.CURRENT.version)

                override fun inspect(path: String): SchemaInventory =
                    SchemaInventory(
                        userVersion = DatabaseSchema.CURRENT.version,
                        tables = emptyMap(),
                        integrityOk = true,
                    )

                override fun repairReadWrite(path: String) {
                    repairCalls += 1
                    assertTrue(fakeFs.isNonEmptyFile("$path-journal"), "journal must still be attached during SQLite replay")
                }
            }
        val conversion =
            DatabaseConversion(
                schema = DatabaseSchema.CURRENT,
                inspector = inspector,
                files = ops,
                backupRoot = "/db/backups",
                salvage =
                    DatabaseSalvage(
                        targetFactory = DatabaseTargetFactory { },
                        copier = DatabaseTableCopier { _, _, _ -> TableCopyResult(emptySet(), emptySet()) },
                        files = ops,
                    ),
            )

        val result = conversion.convert("/db/app.db")

        assertEquals(1, repairCalls)
        assertEquals(DatabaseConversionResult.NoConversion(DatabaseSchema.CURRENT.version), result)
        assertTrue(fakeFs.exists("/db/app.db"))
        assertTrue(fakeFs.isNonEmptyFile("/db/app.db-journal"))
        assertFalse(fakeFs.exists("/db/app.db.previous"))
    }

    private class FakeLocalFileSystem(
        private val files: MutableMap<String, ByteArray>,
        private val refuseDeletePaths: Set<String> = emptySet(),
    ) : LocalFileSystem {
        override fun exists(path: String): Boolean = path in files

        override fun fileLength(path: String): Long = files[path]?.size?.toLong() ?: 0L

        override fun isNonEmptyFile(path: String): Boolean = fileLength(path) > 0L

        override fun isDirectory(path: String): Boolean = false

        override fun listEntries(dirPath: String): List<String> = emptyList()

        override fun mkdirs(dirPath: String): Boolean = true

        override fun copy(
            fromPath: String,
            toPath: String,
        ) {
            val bytes = files[fromPath] ?: error("missing $fromPath")
            files[toPath] = bytes.copyOf()
        }

        override fun rename(
            fromPath: String,
            toPath: String,
        ): Boolean {
            val bytes = files.remove(fromPath) ?: return false
            files[toPath] = bytes
            return true
        }

        override fun delete(path: String): Boolean {
            if (path in refuseDeletePaths) return false
            return files.remove(path) != null
        }

        override fun deleteRecursively(path: String) {
            files.keys.removeAll { it == path || it.startsWith("$path/") }
        }

        override fun childPath(
            parent: String,
            child: String,
        ): String = "$parent/$child"

        override fun readText(path: String): String = files.getValue(path).decodeToString()

        override fun writeText(
            path: String,
            text: String,
        ) {
            files[path] = text.encodeToByteArray()
        }

        override fun sameContent(
            firstPath: String,
            secondPath: String,
        ): Boolean = files[firstPath].contentEquals(files[secondPath])
    }
}
