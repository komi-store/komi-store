package zed.rainxch.core.data.local.db.compat

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SqliteSchemaInspectorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val inspector = SqliteSchemaInspector(::openBundledConnection)

    @Test
    fun reads_the_user_version_tables_and_columns() {
        val file = File(tmp.root, "schema.db")
        BundledSQLiteDriver().open(file.path).use { connection ->
            connection.execSQL("CREATE TABLE installed_apps (packageName TEXT, repoId INTEGER)")
            connection.execSQL("CREATE TABLE favorite_repos (repoId INTEGER)")
            connection.execSQL("PRAGMA user_version = 26")
        }

        val inventory = inspector.inspect(file.path)

        assertEquals(26, inventory.userVersion)
        assertTrue(inventory.integrityOk)
        assertEquals(setOf("packageName", "repoId"), inventory.tables["installed_apps"])
        assertEquals(setOf("repoId"), inventory.tables["favorite_repos"])
    }

    @Test
    fun a_non_database_file_is_reported_as_unreadable() {
        val file = File(tmp.root, "corrupt.db").also { it.writeText("not a sqlite database") }

        val inventory = inspector.inspect(file.path)

        assertFalse(inventory.integrityOk)
        assertTrue(inventory.unreadable)
        assertTrue(inventory.tables.isEmpty())
    }
}
