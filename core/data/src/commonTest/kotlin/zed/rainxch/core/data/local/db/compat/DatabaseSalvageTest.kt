package zed.rainxch.core.data.local.db.compat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class DatabaseSalvageTest {
    @Test
    fun a_successful_salvage_replaces_the_source_with_the_target() {
        val files = RecordingFiles()
        val salvage =
            DatabaseSalvage(
                targetFactory = { path -> files.events += "create:$path" },
                copier =
                    DatabaseTableCopier { source, target, tables ->
                        files.events += "copy:$source->$target:${tables.joinToString()}"
                        TableCopyResult(copiedTables = tables, skippedTables = emptySet())
                    },
                files = files,
            )

        val outcome = salvage.salvage(TEST_DATABASE, setOf("installed_apps")) { files.events += "beforeSwap" }

        assertIs<DatabaseSalvageOutcome.Salvaged>(outcome)
        assertEquals(
            listOf(
                "delete:$TEST_DATABASE.import",
                "create:$TEST_DATABASE.import",
                "copy:$TEST_DATABASE->$TEST_DATABASE.import:installed_apps",
                "beforeSwap",
                "replace:$TEST_DATABASE.import->$TEST_DATABASE",
            ),
            files.events,
        )
    }

    @Test
    fun a_failed_salvage_cleans_the_target_and_keeps_the_source() {
        val files = RecordingFiles()
        val salvage =
            DatabaseSalvage(
                targetFactory = { path -> files.events += "create:$path" },
                copier = { _, _, _ -> error("copy failed") },
                files = files,
            )

        val outcome = salvage.salvage(TEST_DATABASE, setOf("installed_apps")) { files.events += "beforeSwap" }

        val failed = assertIs<DatabaseSalvageOutcome.Failed>(outcome)
        assertEquals("copy failed", failed.cause.message)
        assertFalse(failed.duringSwap)
        assertEquals(
            listOf(
                "delete:$TEST_DATABASE.import",
                "create:$TEST_DATABASE.import",
                "delete:$TEST_DATABASE.import",
            ),
            files.events,
        )
    }

    @Test
    fun a_salvage_without_a_single_copied_table_keeps_the_source() {
        val files = RecordingFiles()
        val salvage =
            DatabaseSalvage(
                targetFactory = { path -> files.events += "create:$path" },
                copier = { _, _, tables -> TableCopyResult(copiedTables = emptySet(), skippedTables = tables) },
                files = files,
            )

        val outcome = salvage.salvage(TEST_DATABASE, setOf("installed_apps")) { files.events += "beforeSwap" }

        assertEquals(DatabaseSalvageOutcome.NothingCopied, outcome)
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
