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
    fun a_failed_table_copy_rolls_back_the_whole_target() {
        val source = File(tmp.root, "source.db")
        val target = File(tmp.root, "target.db")
        BundledSQLiteDriver().open(source.path).use { connection ->
            connection.execSQL("CREATE TABLE a_table (packageName TEXT)")
            connection.execSQL("CREATE TABLE z_table (packageName TEXT)")
            connection.execSQL("INSERT INTO a_table VALUES ('app.one')")
            connection.execSQL("INSERT INTO z_table VALUES ('app.two')")
        }
        BundledSQLiteDriver().open(target.path).use { connection ->
            connection.execSQL("CREATE TABLE a_table (packageName TEXT)")
            connection.execSQL("CREATE TABLE z_table (packageName TEXT, required TEXT NOT NULL)")
        }

        assertFailsWith<Exception> {
            copier.copy(
                sourcePath = source.path,
                targetPath = target.path,
                tables = linkedSetOf("a_table", "z_table"),
            )
        }

        BundledSQLiteDriver().open(target.path).use { connection ->
            connection.prepare("SELECT COUNT(*) FROM a_table").use { statement ->
                assertTrue(statement.step())
                assertEquals(0L, statement.getLong(0))
            }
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
