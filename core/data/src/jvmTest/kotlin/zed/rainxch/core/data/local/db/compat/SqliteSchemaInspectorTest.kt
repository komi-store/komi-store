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
    fun a_non_database_file_is_reported_as_damaged() {
        val file = File(tmp.root, "corrupt.db").also { it.writeText("not a sqlite database") }

        val inventory = inspector.inspect(file.path)

        assertEquals(DatabaseProbe.Damaged, inspector.probe(file.path))
        assertFalse(inventory.integrityOk)
        assertFalse(inventory.unreadable)
        assertTrue(inventory.tables.isEmpty())
    }

    @Test
    fun the_tables_of_a_cut_off_database_are_still_listed() {
        val file = File(tmp.root, "cut.db")
        BundledSQLiteDriver().open(file.path).use { connection ->
            connection.execSQL("CREATE TABLE installed_apps (packageName TEXT)")
            repeat(200) { index -> connection.execSQL("INSERT INTO installed_apps VALUES ('app.$index.${"x".repeat(100)}')") }
            connection.execSQL("PRAGMA user_version = 26")
        }
        file.writeBytes(file.readBytes().let { bytes -> bytes.copyOf(bytes.size / 2) })

        val inventory = inspector.inspect(file.path)

        assertEquals(DatabaseProbe.Damaged, inspector.probe(file.path))
        assertFalse(inventory.integrityOk)
        assertFalse(inventory.unreadable)
        assertEquals(26, inventory.userVersion)
        assertEquals(setOf("installed_apps"), inventory.tables.keys)
    }

    @Test
    fun a_locked_or_unavailable_file_is_unreadable_but_not_damaged() {
        val locked = SqliteSchemaInspector({ error("Error code: 5, message: database is locked") })

        assertEquals(DatabaseProbe.Unreadable, locked.probe("locked.db"))
        assertTrue(locked.inspect("locked.db").unreadable)
    }
}
