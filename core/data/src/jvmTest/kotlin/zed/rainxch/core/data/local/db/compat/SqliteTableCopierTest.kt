package zed.rainxch.core.data.local.db.compat

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SqliteTableCopierTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val copier = SqliteTableCopier(::openBundledConnection)

    @Test
    fun a_table_that_cannot_be_copied_does_not_cost_the_others() {
        val source = File(tmp.root, "source.db")
        val target = File(tmp.root, "target.db")
        BundledSQLiteDriver().open(source.path).use { connection ->
            connection.execSQL("CREATE TABLE a_table (packageName TEXT)")
            connection.execSQL("CREATE TABLE z_table (packageName TEXT)")
            connection.execSQL("INSERT INTO a_table VALUES ('app.one')")
            connection.execSQL("INSERT INTO z_table VALUES ('app.two')")
        }
        BundledSQLiteDriver().open(target.path).use { connection ->
            connection.execSQL("CREATE TABLE a_table (packageName TEXT NOT NULL, required TEXT NOT NULL)")
            connection.execSQL("CREATE TABLE z_table (packageName TEXT)")
        }

        val result =
            copier.copy(
                sourcePath = source.path,
                targetPath = target.path,
                tables = linkedSetOf("a_table", "z_table"),
            )

        assertEquals(setOf("z_table"), result.copiedTables)
        assertEquals(setOf("a_table"), result.skippedTables)
        assertEquals(1L, rowCount(target, "z_table"))
    }

    @Test
    fun a_damaged_table_does_not_cost_the_readable_ones() {
        val source = File(tmp.root, "source.db")
        val target = File(tmp.root, "target.db")
        val tables = linkedSetOf("a_table", "m_table", "z_table")
        BundledSQLiteDriver().open(source.path).use { connection ->
            tables.forEach { table ->
                connection.execSQL("CREATE TABLE $table (packageName TEXT)")
                connection.execSQL("INSERT INTO $table VALUES ('app.one')")
            }
        }
        source.damagePage(source.number("SELECT rootpage FROM sqlite_master WHERE name = 'm_table'"))
        BundledSQLiteDriver().open(target.path).use { connection ->
            tables.forEach { table -> connection.execSQL("CREATE TABLE $table (packageName TEXT)") }
        }

        val result = copier.copy(source.path, target.path, tables)

        assertEquals(setOf("a_table", "z_table"), result.copiedTables)
        assertEquals(setOf("m_table"), result.skippedTables)
        assertEquals(1L, rowCount(target, "a_table"))
        assertEquals(0L, rowCount(target, "m_table"))
        assertEquals(1L, rowCount(target, "z_table"))
        assertEquals(setOf("a_table", "z_table"), result.filledTables)
    }

    @Test
    fun damaged_pages_cost_only_their_own_rows() {
        val source = File(tmp.root, "source.db")
        val target = File(tmp.root, "target.db")
        listOf(source, target).forEach { file ->
            BundledSQLiteDriver().open(file.path).use { connection ->
                connection.execSQL("CREATE TABLE starred_repos (repoId INTEGER PRIMARY KEY NOT NULL, repoName TEXT)")
            }
        }
        BundledSQLiteDriver().open(source.path).use { connection ->
            connection.execSQL(
                "WITH RECURSIVE ids(n) AS (SELECT -500 UNION ALL SELECT n + 1 FROM ids WHERE n < 499) " +
                    "INSERT INTO starred_repos SELECT n * 1000000, printf('%0100d', n) FROM ids",
            )
        }
        val rootPage = source.number("SELECT rootpage FROM sqlite_master WHERE name = 'starred_repos'")
        val lastPage = source.number("PRAGMA page_count")
        val damagedPages = listOf(rootPage + 1, lastPage / 2, lastPage)
        damagedPages.forEach { page -> source.damagePage(page) }

        val result = copier.copy(source.path, target.path, setOf("starred_repos"))

        assertEquals(setOf("starred_repos"), result.skippedTables)
        assertEquals(setOf("starred_repos"), result.filledTables)
        val rowsPerPage = 4096L / 100
        assertTrue(rowCount(target, "starred_repos") >= 1000 - damagedPages.size * rowsPerPage)
    }

    @Test
    fun a_row_with_unreadable_content_costs_only_itself() {
        val source = File(tmp.root, "source.db")
        val target = File(tmp.root, "target.db")
        listOf(source, target).forEach { file ->
            BundledSQLiteDriver().open(file.path).use { connection ->
                connection.execSQL("CREATE TABLE installed_apps (packageName TEXT, releaseNotes TEXT)")
            }
        }
        BundledSQLiteDriver().open(source.path).use { connection ->
            listOf("a", "b", "c").forEach { name ->
                connection.execSQL("INSERT INTO installed_apps VALUES ('$name', '${name.repeat(20_000)}')")
            }
        }
        val pages = source.readBytes().toList().chunked(source.number("PRAGMA page_size"))
        source.damagePage(1 + pages.indexOfFirst { page -> page.count { it == 'b'.code.toByte() } > page.size / 2 })

        val result = copier.copy(source.path, target.path, setOf("installed_apps"))

        assertEquals(setOf("installed_apps"), result.skippedTables)
        BundledSQLiteDriver().open(target.path).use { connection ->
            connection.prepare("SELECT group_concat(packageName) FROM installed_apps").use { statement ->
                assertTrue(statement.step())
                assertEquals("a,c", statement.getText(0))
            }
        }
    }

    @Test
    fun a_full_disk_fails_the_whole_copy() {
        val source = File(tmp.root, "source.db")
        val target = File(tmp.root, "target.db")
        listOf(source, target).forEach { file ->
            BundledSQLiteDriver().open(file.path).use { connection ->
                connection.execSQL("CREATE TABLE installed_apps (packageName TEXT)")
            }
        }
        val fullDiskCopier =
            SqliteTableCopier { path -> FullDiskConnection(openBundledConnection(path)) }

        assertFailsWith<IllegalStateException> {
            fullDiskCopier.copy(source.path, target.path, setOf("installed_apps"))
        }
    }

    @Test
    fun a_failed_detach_does_not_fail_the_committed_copy() {
        val source = File(tmp.root, "source.db")
        val target = File(tmp.root, "target.db")
        BundledSQLiteDriver().open(source.path).use { connection ->
            connection.execSQL("CREATE TABLE installed_apps (packageName TEXT)")
            connection.execSQL("INSERT INTO installed_apps VALUES ('app.one')")
        }
        BundledSQLiteDriver().open(target.path).use { connection ->
            connection.execSQL(
                "CREATE TABLE installed_apps (packageName TEXT, newColumn TEXT DEFAULT 'new')",
            )
        }
        val detachFailingCopier =
            SqliteTableCopier { path -> DetachFailingConnection(openBundledConnection(path)) }

        val result =
            detachFailingCopier.copy(
                sourcePath = source.path,
                targetPath = target.path,
                tables = setOf("installed_apps"),
            )

        assertEquals(setOf("installed_apps"), result.copiedTables)
        BundledSQLiteDriver().open(target.path).use { connection ->
            connection.prepare("SELECT packageName, newColumn FROM installed_apps").use { statement ->
                assertTrue(statement.step())
                assertEquals("app.one", statement.getText(0))
                assertEquals("new", statement.getText(1))
            }
        }
    }

    @Test
    fun copies_shared_columns_and_leaves_new_columns_at_their_defaults() {
        val source = File(tmp.root, "source.db")
        val target = File(tmp.root, "target.db")
        BundledSQLiteDriver().open(source.path).use { connection ->
            connection.execSQL("CREATE TABLE installed_apps (packageName TEXT, repoId INTEGER)")
            connection.execSQL("CREATE TABLE favorite_repos (repoId INTEGER)")
            connection.execSQL("INSERT INTO installed_apps VALUES ('app.one', 42)")
            connection.execSQL("INSERT INTO favorite_repos VALUES (42)")
        }
        BundledSQLiteDriver().open(target.path).use { connection ->
            connection.execSQL(
                "CREATE TABLE installed_apps (packageName TEXT, repoId INTEGER, newColumn TEXT DEFAULT 'new')",
            )
            connection.execSQL(
                "CREATE TABLE favorite_repos (repoId INTEGER, newColumn TEXT DEFAULT 'new')",
            )
        }

        val result =
            copier.copy(
                sourcePath = source.path,
                targetPath = target.path,
                tables = setOf("installed_apps", "favorite_repos", "missing_table"),
            )

        assertEquals(setOf("installed_apps", "favorite_repos"), result.copiedTables)
        assertEquals(setOf("missing_table"), result.skippedTables)
        BundledSQLiteDriver().open(target.path).use { connection ->
            connection.prepare("SELECT packageName, repoId, newColumn FROM installed_apps").use { statement ->
                assertTrue(statement.step())
                assertEquals("app.one", statement.getText(0))
                assertEquals(42L, statement.getLong(1))
                assertEquals("new", statement.getText(2))
            }
            connection.prepare("SELECT repoId FROM favorite_repos").use { statement ->
                assertTrue(statement.step())
                assertEquals(42L, statement.getLong(0))
            }
        }
    }

    private fun rowCount(
        file: File,
        table: String,
    ): Long = file.number("SELECT COUNT(*) FROM $table").toLong()

    private fun File.number(sql: String): Int =
        BundledSQLiteDriver().open(path).use { connection ->
            connection.prepare(sql).use { statement ->
                assertTrue(statement.step())
                statement.getInt(0)
            }
        }

    private fun File.damagePage(page: Int) {
        val pageSize = number("PRAGMA page_size")
        writeBytes(readBytes().also { bytes -> bytes.fill(-1, (page - 1) * pageSize, page * pageSize) })
    }
}

private class DetachFailingConnection(
    private val delegate: SqlConnection,
) : SqlConnection {
    override fun execute(sql: String) {
        if (sql == DatabaseSql.detach()) error("detach failed")
        delegate.execute(sql)
    }

    override fun <T> query(
        sql: String,
        read: (SqlRow) -> T,
    ): T = delegate.query(sql, read)

    override fun close() {
        delegate.close()
    }
}

private class FullDiskConnection(
    private val delegate: SqlConnection,
) : SqlConnection by delegate {
    override fun execute(sql: String) {
        if (sql.startsWith("INSERT")) error("Error code: 13, message: database or disk is full")
        delegate.execute(sql)
    }
}
