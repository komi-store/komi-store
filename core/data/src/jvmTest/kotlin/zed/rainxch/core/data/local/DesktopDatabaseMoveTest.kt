package zed.rainxch.core.data.local

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopDatabaseMoveTest {
    private val root = Files.createTempDirectory("komi-database-move").toFile()
    private val appDir = File(root, "app").apply { mkdirs() }
    private val tmpDir = File(root, "tmp").apply { mkdirs() }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun the_old_database_moves_with_its_log() {
        File(tmpDir, "komi.db").writeText("old")
        File(tmpDir, "komi.db-wal").writeText("log")

        DesktopAppDataPaths.migrateDatabaseFromTmp("komi.db", appDir, tmpDir)

        assertEquals("old", File(appDir, "komi.db").readText())
        assertEquals("log", File(appDir, "komi.db-wal").readText())
    }

    @Test
    fun an_old_log_does_not_join_a_database_that_already_moved() {
        File(appDir, "komi.db").writeText("current")
        File(tmpDir, "komi.db-wal").writeText("old log")

        DesktopAppDataPaths.migrateDatabaseFromTmp("komi.db", appDir, tmpDir)

        assertEquals(listOf("komi.db"), appDir.list().orEmpty().toList())
    }
}
