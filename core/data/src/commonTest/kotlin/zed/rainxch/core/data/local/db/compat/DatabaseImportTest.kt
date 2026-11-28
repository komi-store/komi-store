package zed.rainxch.core.data.local.db.compat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class DatabaseImportTest {
    @Test
    fun a_successful_import_replaces_the_source_with_the_target() {
        val files = RecordingFiles()
        val importer =
            DatabaseImport(
                targetFactory = { path -> files.events += "create:$path" },
                copier =
                    DatabaseTableCopier { source, target, tables ->
                        files.events += "copy:$source->$target:${tables.joinToString()}"
                        TableCopyResult(copiedTables = tables, skippedTables = emptySet())
                    },
                files = files,
            )

        val outcome = importer.import(TEST_DATABASE, setOf("installed_apps"))

        assertIs<DatabaseImportOutcome.Imported>(outcome)
        assertEquals(
            listOf(
                "delete:$TEST_DATABASE.import",
                "create:$TEST_DATABASE.import",
                "copy:$TEST_DATABASE->$TEST_DATABASE.import:installed_apps",
                "replace:$TEST_DATABASE.import->$TEST_DATABASE",
            ),
            files.events,
        )
    }

    @Test
    fun a_failed_import_cleans_the_target_and_keeps_the_source() {
        val files = RecordingFiles()
        val importer =
            DatabaseImport(
                targetFactory = { path -> files.events += "create:$path" },
                copier = { _, _, _ -> error("copy failed") },
                files = files,
            )

        val outcome = importer.import(TEST_DATABASE, setOf("installed_apps"))

        val failed = assertIs<DatabaseImportOutcome.Failed>(outcome)
        assertEquals("copy failed", failed.cause.message)
        assertEquals(
            listOf(
                "delete:$TEST_DATABASE.import",
                "create:$TEST_DATABASE.import",
                "delete:$TEST_DATABASE.import",
            ),
            files.events,
        )
    }
}
