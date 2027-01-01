package zed.rainxch.core.data.local.db.compat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DatabaseConversionTest {
    private val contract =
        TableContract(
            required = mapOf("installed_apps" to setOf("packageName")),
        )

    @Test
    fun a_missing_file_needs_no_conversion() {
        val files = RecordingFiles(exists = false)

        val result = conversion(files = files, inventory = null).convert(TEST_DATABASE)

        assertEquals(DatabaseConversionResult.NoConversion(sourceVersion = 0), result)
        assertTrue(files.events.isEmpty())
    }

    @Test
    fun a_current_schema_is_opened_without_a_backup() {
        val files = RecordingFiles()

        val result = conversion(files = files, inventory = currentInventory()).convert(TEST_DATABASE)

        assertEquals(DatabaseConversionResult.NoConversion(sourceVersion = CURRENT), result)
        assertTrue(files.events.isEmpty())
    }

    @Test
    fun an_older_schema_is_backed_up_for_room_migrations() {
        val files = RecordingFiles()

        val result =
            conversion(
                files = files,
                inventory = SchemaInventory(21, validTables()),
            ).convert(TEST_DATABASE)

        assertEquals(
            DatabaseConversionResult.BackedUpForUpgrade(
                sourceVersion = 21,
                backupPath = TEST_BACKUP,
            ),
            result,
        )
        assertEquals(listOf("backup:$TEST_DATABASE->$TEST_BACKUP_ROOT"), files.events)
    }

    @Test
    fun a_version_without_a_migration_path_is_salvaged_instead_of_upgraded() {
        val files = RecordingFiles()

        val result =
            conversion(
                files = files,
                inventory = SchemaInventory(23, validTables()),
            ).convert(TEST_DATABASE)

        assertEquals(
            DatabaseConversionResult.SalvagedFromNewer(
                sourceVersion = 23,
                backupPath = TEST_BACKUP,
                droppedTables = emptySet(),
                copiedTables = setOf("installed_apps"),
                skippedTables = emptySet(),
            ),
            result,
        )
        assertEquals(
            listOf(
                "backup:$TEST_DATABASE->$TEST_BACKUP_ROOT",
                "delete:$TEST_DATABASE.import",
                "create:$TEST_DATABASE.import",
                "copy:$TEST_DATABASE->$TEST_DATABASE.import",
                "replace:$TEST_DATABASE.import->$TEST_DATABASE",
            ),
            files.events,
        )
    }

    @Test
    fun a_current_database_never_evaluates_the_lazy_backup_root() {
        val files = RecordingFiles()
        val conversion =
            DatabaseConversion(
                schema = DatabaseSchema(version = CURRENT, contract = contract),
                inspector =
                    object : DatabaseFileInspector {
                        override fun probe(path: String): DatabaseProbe = DatabaseProbe.Version(CURRENT)

                        override fun inspect(path: String): SchemaInventory = error("current database must not be fully inspected")
                    },
                files = files,
                backupRoots = { error("the backup roots must not be evaluated on the fast path") },
                salvage =
                    DatabaseSalvage(
                        targetFactory = { path -> files.events += "create:$path" },
                        copier = { _, _, _ -> error("current database must not be copied") },
                        files = files,
                    ),
            )

        val result = conversion.convert(TEST_DATABASE)

        assertEquals(DatabaseConversionResult.NoConversion(CURRENT), result)
        assertTrue(files.events.isEmpty())
    }

    @Test
    fun a_current_database_skips_the_full_inspection_and_backup() {
        val files = RecordingFiles()
        val conversion =
            DatabaseConversion(
                schema = DatabaseSchema(version = CURRENT, contract = contract),
                inspector =
                    object : DatabaseFileInspector {
                        override fun probe(path: String): DatabaseProbe = DatabaseProbe.Version(CURRENT)

                        override fun inspect(path: String): SchemaInventory = error("current database must not be fully inspected")
                    },
                files = files,
                backupRoot = TEST_BACKUP_ROOT,
                salvage =
                    DatabaseSalvage(
                        targetFactory = { path -> files.events += "create:$path" },
                        copier = { _, _, _ -> error("current database must not be copied") },
                        files = files,
                    ),
            )

        val result = conversion.convert(TEST_DATABASE)

        assertEquals(DatabaseConversionResult.NoConversion(CURRENT), result)
        assertTrue(files.events.isEmpty())
    }

    @Test
    fun a_newer_additive_schema_is_salvaged_after_the_backup() {
        val files = RecordingFiles()

        val result =
            conversion(
                files = files,
                inventory = SchemaInventory(CURRENT + 1, validTables()),
            ).convert(TEST_DATABASE)

        assertEquals(
            DatabaseConversionResult.SalvagedFromNewer(
                sourceVersion = CURRENT + 1,
                backupPath = TEST_BACKUP,
                droppedTables = emptySet(),
                copiedTables = setOf("installed_apps"),
                skippedTables = emptySet(),
            ),
            result,
        )
        assertEquals(
            listOf(
                "backup:$TEST_DATABASE->$TEST_BACKUP_ROOT",
                "delete:$TEST_DATABASE.import",
                "create:$TEST_DATABASE.import",
                "copy:$TEST_DATABASE->$TEST_DATABASE.import",
                "replace:$TEST_DATABASE.import->$TEST_DATABASE",
            ),
            files.events,
        )
    }

    @Test
    fun a_failed_salvage_keeps_the_live_database_and_the_backup() {
        val files = RecordingFiles()

        val failure =
            assertFailsWith<DatabaseConversionBlockedException> {
                conversion(
                    files = files,
                    inventory = SchemaInventory(CURRENT + 1, validTables()),
                    copier = { _, _, _ -> error("copy failed") },
                ).convert(TEST_DATABASE)
            }

        assertEquals(DatabaseConversionBlockedException.Reason.OPEN_FAILED_AFTER_BACKUP, failure.reason)
        assertEquals(CURRENT + 1, failure.sourceVersion)
        assertEquals(TEST_BACKUP, failure.backupPath)
        assertEquals("copy failed", failure.cause?.message)
        assertFalse("delete:$TEST_DATABASE" in files.events)
        assertTrue(files.events.none { event -> event.startsWith("replace:") })
    }

    @Test
    fun a_healthy_database_is_never_emptied_when_no_table_could_be_copied() {
        val files = RecordingFiles()

        assertFailsWith<DatabaseConversionBlockedException> {
            conversion(
                files = files,
                inventory = currentInventory(),
                copier = { _, _, tables -> TableCopyResult(copiedTables = emptySet(), skippedTables = tables) },
            ).recoverAfterOpenFailure(TEST_DATABASE)
        }

        assertFalse("delete:$TEST_DATABASE" in files.events)
    }

    @Test
    fun a_full_disk_during_the_salvage_never_empties_a_damaged_database() {
        val files = RecordingFiles()

        assertFailsWith<DatabaseConversionBlockedException> {
            conversion(
                files = files,
                inventory = SchemaInventory(CURRENT, validTables(), integrityOk = false),
                copier = { _, _, _ -> error("Error code: 13, message: database or disk is full") },
            ).recoverAfterOpenFailure(TEST_DATABASE)
        }

        assertFalse("delete:$TEST_DATABASE" in files.events)
        assertNull(files.readText("$TEST_DATABASE.recover"), "the next start must try to open the database first")
    }

    @Test
    fun an_incompatible_newer_schema_is_backed_up_and_recreated() {
        val files = RecordingFiles()

        val result =
            conversion(
                files = files,
                inventory = SchemaInventory(CURRENT + 1, mapOf("installed_apps" to setOf("otherColumn"))),
                copier = { _, _, tables -> TableCopyResult(copiedTables = emptySet(), skippedTables = tables) },
            ).convert(TEST_DATABASE)

        assertEquals(
            DatabaseConversionResult.Recreated(
                sourceVersion = CURRENT + 1,
                backupPath = TEST_BACKUP,
                reason = CompatibilityPlan.Reason.MISSING_REQUIRED_COLUMN,
                missingTable = "installed_apps",
                missingColumn = "packageName",
            ),
            result,
        )
        assertEquals(
            listOf(
                "backup:$TEST_DATABASE->$TEST_BACKUP_ROOT",
                "delete:$TEST_DATABASE.import",
                "create:$TEST_DATABASE.import",
                "delete:$TEST_DATABASE.import",
                "delete:$TEST_DATABASE",
            ),
            files.events,
        )
    }

    @Test
    fun an_unreadable_database_is_left_alone_without_one_more_copy() {
        val files = RecordingFiles()

        val failure =
            assertFailsWith<DatabaseConversionBlockedException> {
                conversion(
                    files = files,
                    inventory =
                        SchemaInventory(
                            userVersion = 0,
                            tables = emptyMap(),
                            integrityOk = false,
                            unreadable = true,
                        ),
                ).convert(TEST_DATABASE)
            }

        assertEquals(
            DatabaseConversionBlockedException.Reason.UNREADABLE_DATABASE,
            failure.reason,
        )
        assertTrue(files.events.isEmpty())
        assertNull(failure.backupPath)
    }

    @Test
    fun a_file_that_is_no_database_gives_way_to_a_fresh_one_and_keeps_a_copy() {
        val files = RecordingFiles()
        val conversion =
            conversion(
                files = files,
                inspector =
                    object : DatabaseFileInspector {
                        override fun probe(path: String): DatabaseProbe = DatabaseProbe.Damaged

                        override fun inspect(path: String): SchemaInventory =
                            SchemaInventory(userVersion = 0, tables = emptyMap(), integrityOk = false)
                    },
            )

        val result = conversion.convert(TEST_DATABASE)

        assertEquals(TEST_BACKUP, assertIs<DatabaseConversionResult.Recreated>(result).backupPath)
        assertEquals(
            listOf("backup:$TEST_DATABASE->$TEST_BACKUP_ROOT", "delete:$TEST_DATABASE"),
            files.events,
        )
    }

    @Test
    fun a_backup_that_fails_in_the_first_folder_goes_to_the_next_one() {
        val files = RecordingFiles(failingBackupRoots = setOf("/external/backups"))
        val conversion =
            conversion(
                files = files,
                inventory = SchemaInventory(21, validTables()),
                backupRoots = listOf("/external/backups", TEST_BACKUP_ROOT),
            )

        val result = conversion.convert(TEST_DATABASE)

        assertEquals(DatabaseConversionResult.BackedUpForUpgrade(sourceVersion = 21, backupPath = TEST_BACKUP), result)
        assertEquals(
            listOf("backup:$TEST_DATABASE->/external/backups", "backup:$TEST_DATABASE->$TEST_BACKUP_ROOT"),
            files.events,
        )
    }

    @Test
    fun a_locked_file_that_could_not_be_deleted_is_recovered_at_the_next_start() {
        val files = RecordingFiles(isLocked = true)
        val damaged = SchemaInventory(CURRENT, emptyMap(), integrityOk = false)

        assertFailsWith<DatabaseConversionBlockedException> {
            conversion(files = files, inventory = damaged).recoverAfterOpenFailure(TEST_DATABASE)
        }
        files.isLocked = false

        val nextStart = conversion(files = files, inventory = damaged)
        assertIs<DatabaseConversionResult.Recreated>(nextStart.convert(TEST_DATABASE))
        assertNull(files.readText("$TEST_DATABASE.recover"))
    }

    @Test
    fun a_locked_file_that_could_not_be_replaced_is_recovered_at_the_next_start() {
        val files = RecordingFiles(isLocked = true)

        assertFailsWith<DatabaseConversionBlockedException> {
            conversion(files = files, inventory = currentInventory()).recoverAfterOpenFailure(TEST_DATABASE)
        }
        assertNull(files.readText("$TEST_DATABASE.notice"), "nothing was recovered yet")
        files.isLocked = false

        val nextStart = conversion(files = files, inventory = currentInventory())
        assertIs<DatabaseConversionResult.SalvagedFromNewer>(nextStart.convert(TEST_DATABASE))
        assertEquals(DatabaseConversionResult.NoConversion(CURRENT), nextStart.convert(TEST_DATABASE))
    }

    @Test
    fun a_crash_over_a_damaged_page_is_repaired_at_the_next_start() {
        val files = RecordingFiles()
        val opened = conversion(files = files, inventory = currentInventory())
        assertEquals(DatabaseConversionResult.NoConversion(CURRENT), opened.convert(TEST_DATABASE))

        opened.repairAfterCrash(TEST_DATABASE, IllegalStateException("something else"))
        assertEquals(DatabaseConversionResult.NoConversion(CURRENT), opened.convert(TEST_DATABASE))

        opened.repairAfterCrash(TEST_DATABASE, IllegalStateException("Error code: 11, message: database disk image is malformed"))
        assertIs<DatabaseConversionResult.SalvagedFromNewer>(opened.convert(TEST_DATABASE))
        assertEquals(DatabaseConversionResult.NoConversion(CURRENT), opened.convert(TEST_DATABASE))
    }

    @Test
    fun a_failed_backup_leaves_the_live_database_untouched() {
        val files = RecordingFiles(backupResult = null)

        val failure =
            assertFailsWith<DatabaseConversionBlockedException> {
                conversion(
                    files = files,
                    inventory =
                        SchemaInventory(CURRENT + 1, mapOf("installed_apps" to setOf("otherColumn"))),
                ).convert(TEST_DATABASE)
            }

        assertEquals(CURRENT + 1, failure.sourceVersion)
        assertIs<CompatibilityPlan.Recreate>(failure.plan)
        assertEquals(listOf("backup:$TEST_DATABASE->$TEST_BACKUP_ROOT"), files.events)
    }

    @Test
    fun a_failed_backup_blocks_a_salvage_before_the_target_is_created() {
        val files = RecordingFiles(backupResult = null)

        val failure =
            assertFailsWith<DatabaseConversionBlockedException> {
                conversion(
                    files = files,
                    inventory = SchemaInventory(CURRENT + 1, validTables()),
                ).convert(TEST_DATABASE)
            }

        assertIs<CompatibilityPlan.SalvageFromNewer>(failure.plan)
        assertEquals(listOf("backup:$TEST_DATABASE->$TEST_BACKUP_ROOT"), files.events)
    }

    @Test
    fun a_failed_open_of_a_corrupt_current_database_recreates_it() {
        val files = RecordingFiles()
        val conversion =
            conversion(
                files = files,
                inventory =
                    SchemaInventory(
                        userVersion = CURRENT,
                        tables = emptyMap(),
                        integrityOk = false,
                    ),
            )

        val result = conversion.recoverAfterOpenFailure(TEST_DATABASE)

        assertIs<DatabaseConversionResult.Recreated>(result)
        assertEquals(
            listOf("backup:$TEST_DATABASE->$TEST_BACKUP_ROOT", "delete:$TEST_DATABASE"),
            files.events,
        )
    }

    @Test
    fun a_current_database_rejected_by_room_is_backed_up_and_salvaged() {
        val files = RecordingFiles()
        val conversion = conversion(files = files, inventory = currentInventory())

        val result = conversion.recoverAfterOpenFailure(TEST_DATABASE)

        assertEquals(
            DatabaseConversionResult.SalvagedFromNewer(
                sourceVersion = CURRENT,
                backupPath = TEST_BACKUP,
                droppedTables = emptySet(),
                copiedTables = setOf("installed_apps"),
                skippedTables = emptySet(),
            ),
            result,
        )
        assertEquals(
            listOf(
                "backup:$TEST_DATABASE->$TEST_BACKUP_ROOT",
                "delete:$TEST_DATABASE.import",
                "create:$TEST_DATABASE.import",
                "copy:$TEST_DATABASE->$TEST_DATABASE.import",
                "replace:$TEST_DATABASE.import->$TEST_DATABASE",
            ),
            files.events,
        )
    }

    @Test
    fun an_older_database_rejected_by_room_is_backed_up_and_salvaged() {
        val files = RecordingFiles()
        val conversion = conversion(files = files, inventory = SchemaInventory(21, validTables()))

        val result = conversion.recoverAfterOpenFailure(TEST_DATABASE)

        assertEquals(
            DatabaseConversionResult.SalvagedFromNewer(
                sourceVersion = 21,
                backupPath = TEST_BACKUP,
                droppedTables = emptySet(),
                copiedTables = setOf("installed_apps"),
                skippedTables = emptySet(),
            ),
            result,
        )
        assertEquals(
            listOf(
                "backup:$TEST_DATABASE->$TEST_BACKUP_ROOT",
                "delete:$TEST_DATABASE.import",
                "create:$TEST_DATABASE.import",
                "copy:$TEST_DATABASE->$TEST_DATABASE.import",
                "replace:$TEST_DATABASE.import->$TEST_DATABASE",
            ),
            files.events,
        )
    }

    private fun conversion(
        files: RecordingFiles,
        inventory: SchemaInventory? = null,
        inspector: DatabaseFileInspector =
            DatabaseFileInspector.inspectOnly {
                inventory ?: error("inspector must not be called for a missing file")
            },
        backupRoots: List<String> = listOf(TEST_BACKUP_ROOT),
        copier: DatabaseTableCopier =
            DatabaseTableCopier { source, target, tables ->
                files.events += "copy:$source->$target"
                TableCopyResult(copiedTables = tables, skippedTables = emptySet())
            },
    ): DatabaseConversion =
        DatabaseConversion(
            schema = DatabaseSchema(version = CURRENT, contract = contract),
            inspector = inspector,
            files = files,
            backupRoots = { backupRoots },
            salvage =
                DatabaseSalvage(
                    targetFactory = { path -> files.events += "create:$path" },
                    copier = copier,
                    files = files,
                ),
        )

    private fun validTables(): Map<String, Set<String>> = mapOf("installed_apps" to setOf("packageName"))

    private fun currentInventory(): SchemaInventory = SchemaInventory(CURRENT, validTables())

    private companion object {
        const val CURRENT = 26
    }
}
