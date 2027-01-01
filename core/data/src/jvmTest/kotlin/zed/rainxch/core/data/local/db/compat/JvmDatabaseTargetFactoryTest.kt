package zed.rainxch.core.data.local.db.compat

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JvmDatabaseTargetFactoryTest {
    @Test
    fun creates_a_current_schema_database_at_the_requested_path() {
        val dir = createTempDir()
        val target = File(dir, "target.db")
        try {
            JvmDatabaseTargetFactory().create(target.path)

            val inventory = SqliteSchemaInspector(::openBundledConnection).inspect(target.path)
            assertEquals(CURRENT_SCHEMA_VERSION, inventory.userVersion)
            assertTrue(inventory.integrityOk)
            assertTrue(inventory.tables.containsKey("installed_apps"))
            assertTrue(inventory.tables.getValue("installed_apps").contains("updateCheckMetadataJson"))
            assertTrue(inventory.tables.getValue("update_fences").contains("revision"))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun createTempDir(): File =
        File.createTempFile("komi-target-", "").let { file ->
            file.delete()
            file.mkdirs()
            file
        }
}
