package zed.rainxch.core.data.local.db.compat

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.DatabaseTestFixtures
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.insertRows
import zed.rainxch.core.data.local.db.buildDatabase
import zed.rainxch.core.data.local.db.buildTemporaryDatabase
import zed.rainxch.core.domain.diagnostics.DbMigrationOutcome
import zed.rainxch.core.domain.diagnostics.DiagnosticEvent
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.system.DatabaseRecoverySource
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DatabaseBootstrapTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val inspector: DatabaseFileInspector = SqliteSchemaInspector(::openBundledReadOnlyConnection)
    private val files = LocalDatabaseFileOperations()
    private val backupRoot: File
        get() = File(tmp.root, "app-backups")

    @Test
    fun an_older_database_is_backed_up_before_room_migrates_it() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, 25).use { it.insertRows() }

        var backupAtOpen: File? = null
        val database =
            bootstrap(
                dbFile = dbFile,
                openDatabase = { path ->
                    backupAtOpen = onlyBackupDir()
                    buildDatabase(File(path))
                },
            ).openBlocking()
        val backupDir = assertNotNull(backupAtOpen, "the backup must exist before Room is built")
        try {
            runBlocking {
                val app = assertNotNull(database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE))
                assertEquals("1.0.0", app.installedVersion)
            }
        } finally {
            database.close()
        }

        assertEquals(CURRENT_SCHEMA_VERSION, inspector.inspect(dbFile.path).userVersion)
        assertEquals(25, inspector.inspect(File(backupDir, dbFile.name).path).userVersion)
    }

    @Test
    fun a_published_db26_is_backed_up_before_room_migrates_it_to_27() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, 26).use { connection ->
            connection.insertRows()
            connection.execSQL("INSERT INTO update_fences (packageName, revision) VALUES ('${DatabaseTestFixtures.PACKAGE}', 5)")
        }

        var backupAtOpen: File? = null
        val bootstrap =
            bootstrap(
                dbFile = dbFile,
                openDatabase = { path ->
                    backupAtOpen = onlyBackupDir()
                    buildDatabase(File(path))
                },
            )
        val database = bootstrap.openBlocking()
        try {
            runBlocking {
                val app = assertNotNull(database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE))
                assertEquals("1.0.0", app.installedVersion)
                assertEquals(5L, database.updateFenceDao.revisionOf(DatabaseTestFixtures.PACKAGE))
            }
        } finally {
            database.close()
        }

        val backupDir = assertNotNull(backupAtOpen, "the backup must exist before Room is built")
        assertEquals(26, inspector.inspect(File(backupDir, dbFile.name).path).userVersion)
        assertEquals(CURRENT_SCHEMA_VERSION, inspector.inspect(dbFile.path).userVersion)
        assertNull(bootstrap.consumeRecovery(), "a published DB26 is a normal upgrade, not a recovery")
    }

    @Test
    fun a_db26_carried_over_with_snapshot_columns_is_migrated_without_recreate() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, 26).use { connection ->
            connection.insertRows()
            connection.addSnapshotColumns()
        }

        val bootstrap = bootstrap(dbFile = dbFile)
        val database = bootstrap.openBlocking()
        try {
            runBlocking {
                val app = assertNotNull(database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE))
                assertEquals("1.0.0", app.installedVersion)
            }
        } finally {
            database.close()
        }

        assertEquals(CURRENT_SCHEMA_VERSION, inspector.inspect(dbFile.path).userVersion)
        assertNull(bootstrap.consumeRecovery(), "the add-if-missing migration must not recreate")
    }

    @Test
    fun a_db26_that_fails_to_open_is_salvaged_into_db27() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, 26).use { connection ->
            connection.insertRows()
            connection.execSQL("ALTER TABLE installed_apps DROP COLUMN repoDescription")
        }

        val bootstrap = bootstrap(dbFile = dbFile, openDatabase = failingOpens(2))
        val database = bootstrap.openBlocking()
        try {
            runBlocking {
                val app = assertNotNull(database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE))
                assertEquals("1.0.0", app.installedVersion)
            }
        } finally {
            database.close()
        }

        assertIs<DatabaseConversionResult.SalvagedFromNewer>(bootstrap.consumeRecovery())
        val sourceBackup =
            backupDirs().first { dir -> inspector.inspect(File(dir, dbFile.name).path).userVersion == 26 }
        assertEquals(26, inspector.inspect(File(sourceBackup, dbFile.name).path).userVersion)
        assertEquals(CURRENT_SCHEMA_VERSION, inspector.inspect(dbFile.path).userVersion)
    }

    @Test
    fun reports_upgrade_only_after_the_database_is_open() =
        runBlocking {
            val dbFile = File(tmp.root, "github_store.db")
            DatabaseTestFixtures.openAtVersion(dbFile, 25).use { it.insertRows() }
            val events = mutableListOf<DiagnosticEvent>()

            val database =
                bootstrap(
                    dbFile = dbFile,
                    reporter = DiagnosticReporter { events += it },
                ).openBlocking()
            try {
                assertNotNull(database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE))
            } finally {
                database.close()
            }

            val migration = assertIs<DbMigrationOutcome>(events.single())
            assertEquals("db.migrationOutcome", migration.eventName)
            assertEquals("upgraded", migration.outcome)
            assertEquals(25, migration.sourceVersion)
            assertEquals(CURRENT_SCHEMA_VERSION, migration.targetVersion)
        }

    @Test
    fun a_newer_additive_database_is_salvaged_into_the_current_schema() {
        val dbFile = File(tmp.root, "github_store.db")
        createCompatibleNewerDatabase(dbFile)

        val database = bootstrap(dbFile = dbFile).openBlocking()
        try {
            runBlocking {
                val app = assertNotNull(database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE))
                assertEquals("1.0.0", app.installedVersion)
            }
        } finally {
            database.close()
        }

        val live = inspector.inspect(dbFile.path)
        assertEquals(CURRENT_SCHEMA_VERSION, live.userVersion)
        assertFalse(live.tables.getValue("installed_apps").contains("futureColumn"))
        assertEquals(
            CURRENT_SCHEMA_VERSION + 1,
            inspector.inspect(File(onlyBackupDir(), dbFile.name).path).userVersion,
        )
        assertFalse(File("${dbFile.path}.import").exists())
    }

    @Test
    fun a_failed_salvage_keeps_the_library_and_runs_on_a_temporary_database() {
        val dbFile = File(tmp.root, "github_store.db")
        createCompatibleNewerDatabase(dbFile)
        val original = dbFile.readBytes()
        val bootstrap =
            bootstrap(
                dbFile = dbFile,
                salvage =
                    DatabaseSalvage(
                        targetFactory = JvmDatabaseTargetFactory(),
                        copier = { _, _, _ -> error("copy failed") },
                        files = files,
                    ),
            )

        val database = bootstrap.openBlocking()
        try {
            runBlocking { assertNull(database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE)) }
        } finally {
            database.close()
        }

        assertContentEquals(original, dbFile.readBytes())
        val notice = assertNotNull(bootstrap.consumeRecoveryNotice())
        assertEquals(DatabaseRecoverySource.Outcome.UNAVAILABLE, notice.outcome)
        val backup = File(onlyBackupDir(), dbFile.name)
        assertEquals(CURRENT_SCHEMA_VERSION + 1, inspector.inspect(backup.path).userVersion)
        assertEquals("1.0.0", installedVersionIn(backup))
        assertFalse(File("${dbFile.path}.import").exists())
    }

    @Test
    fun one_failed_open_of_a_healthy_database_is_retried_without_a_recovery() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, CURRENT_SCHEMA_VERSION).use { it.insertRows() }
        val bootstrap = bootstrap(dbFile = dbFile, openDatabase = failingOpens(1))

        val database = bootstrap.openBlocking()
        try {
            runBlocking { assertNotNull(database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE)) }
        } finally {
            database.close()
        }

        assertNull(bootstrap.recoveryNotice.value)
        assertTrue(backupDirs().isEmpty())
    }

    @Test
    fun a_healthy_database_that_keeps_failing_to_open_is_copied_into_a_new_one() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, CURRENT_SCHEMA_VERSION).use { it.insertRows() }
        val bootstrap = bootstrap(dbFile = dbFile, openDatabase = failingOpens(2))

        val database = bootstrap.openBlocking()
        try {
            runBlocking {
                val app = assertNotNull(database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE))
                assertEquals("1.0.0", app.installedVersion)
            }
        } finally {
            database.close()
        }

        val notice = assertNotNull(bootstrap.recoveryNotice.value)
        assertEquals(DatabaseRecoverySource.Outcome.RESTORED, notice.outcome)
        assertEquals("1.0.0", installedVersionIn(File(onlyBackupDir(), dbFile.name)))
    }

    @Test
    fun a_recovery_notice_waits_for_the_next_start_until_it_was_seen() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, CURRENT_SCHEMA_VERSION).use { it.insertRows() }
        bootstrap(dbFile = dbFile, openDatabase = failingOpens(2)).openBlocking().close()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val nextStart = bootstrap(dbFile = dbFile, scope = scope)
        nextStart.openBlocking().close()
        assertEquals(DatabaseRecoverySource.Outcome.RESTORED, nextStart.consumeRecoveryNotice()?.outcome)
        runBlocking {
            scope.coroutineContext.job.children
                .forEach { it.join() }
        }

        val laterStart = bootstrap(dbFile = dbFile)
        laterStart.openBlocking().close()
        assertNull(laterStart.recoveryNotice.value)
    }

    @Test
    fun a_recovery_cut_off_right_after_the_swap_is_still_explained_at_the_next_start() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, CURRENT_SCHEMA_VERSION).use { it.insertRows() }
        val cutOff =
            object : DatabaseFileOperations by files {
                override fun replace(
                    fromPath: String,
                    toPath: String,
                ) {
                    files.replace(fromPath, toPath)
                    throw InternalError("power loss")
                }
            }
        assertFailsWith<InternalError> {
            bootstrap(dbFile = dbFile, files = cutOff, openDatabase = failingOpens(2)).openBlocking()
        }

        val nextStart = bootstrap(dbFile = dbFile)
        nextStart.openBlocking().close()

        assertEquals(DatabaseRecoverySource.Outcome.RESTORED, nextStart.recoveryNotice.value?.outcome)
        assertEquals("1.0.0", installedVersionIn(dbFile))
    }

    @Test
    fun a_damaged_page_of_the_table_list_keeps_the_tables_in_front_of_it() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, CURRENT_SCHEMA_VERSION).use { it.insertRows() }
        val bytes = dbFile.readBytes()
        val pageSize = ByteBuffer.wrap(bytes).getShort(PAGE_SIZE_OFFSET).toInt()
        val lastListPage = ByteBuffer.wrap(bytes).getInt(LAST_LIST_PAGE_OFFSET)
        bytes.fill(-1, (lastListPage - 1) * pageSize, lastListPage * pageSize)
        dbFile.writeBytes(bytes)
        val bootstrap = bootstrap(dbFile = dbFile, openDatabase = failingOpens(2))

        bootstrap.openBlocking().close()

        assertEquals(DatabaseRecoverySource.Outcome.PARTLY_RESTORED, bootstrap.recoveryNotice.value?.outcome)
        assertEquals("1.0.0", installedVersionIn(dbFile))
    }

    @Test
    fun a_locked_database_is_left_alone_and_read_again_at_the_next_start() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, CURRENT_SCHEMA_VERSION).use { it.insertRows() }
        val original = dbFile.readBytes()
        val bootstrap =
            bootstrap(
                dbFile = dbFile,
                openDatabase = { error("Error code: 5, message: database is locked") },
            )

        bootstrap.openBlocking().close()

        assertEquals(DatabaseRecoverySource.Outcome.UNAVAILABLE, bootstrap.recoveryNotice.value?.outcome)
        assertIs<DatabaseGateState.Blocked>(bootstrap.state.value)
        assertTrue(bootstrap.isTemporarySession)
        assertContentEquals(original, dbFile.readBytes())
        assertTrue(backupDirs().isEmpty())

        val database = bootstrap(dbFile = dbFile).openBlocking()
        try {
            runBlocking { assertNotNull(database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE)) }
        } finally {
            database.close()
        }
    }

    @Test
    fun a_database_that_cannot_be_written_is_kept_and_does_not_fail_the_start() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, CURRENT_SCHEMA_VERSION).use { it.insertRows() }
        assertTrue(dbFile.setReadOnly())
        val bootstrap = bootstrap(dbFile = dbFile)
        try {
            val database = bootstrap.openBlocking()
            try {
                runBlocking { database.installedAppDao.insertApp(DatabaseTestFixtures.installedAppRow()) }
            } finally {
                database.close()
            }
        } finally {
            assertTrue(dbFile.setWritable(true))
        }

        assertEquals(DatabaseRecoverySource.Outcome.UNAVAILABLE, bootstrap.recoveryNotice.value?.outcome)
        assertTrue(backupDirs().isEmpty())
        assertEquals("1.0.0", installedVersionIn(dbFile))
    }

    @Test
    fun a_file_that_is_no_database_is_replaced_once_and_kept_as_a_copy() {
        val dbFile = File(tmp.root, "github_store.db").also { it.writeText("not a sqlite database") }
        val bootstrap = bootstrap(dbFile = dbFile)

        bootstrap.openBlocking().close()
        bootstrap(dbFile = dbFile).openBlocking().close()

        assertEquals(DatabaseRecoverySource.Outcome.STARTED_EMPTY, bootstrap.recoveryNotice.value?.outcome)
        assertEquals("not a sqlite database", File(onlyBackupDir(), dbFile.name).readText())
        assertEquals(CURRENT_SCHEMA_VERSION, inspector.inspect(dbFile.path).userVersion)
    }

    @Test
    fun an_incompatible_newer_database_is_backed_up_and_replaced() {
        val dbFile = File(tmp.root, "github_store.db")
        createIncompatibleNewerDatabase(dbFile)

        val database = bootstrap(dbFile = dbFile).openBlocking()
        try {
            runBlocking { assertNull(database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE)) }
        } finally {
            database.close()
        }

        assertEquals(CURRENT_SCHEMA_VERSION, inspector.inspect(dbFile.path).userVersion)
        val backup = File(onlyBackupDir(), dbFile.name)
        assertEquals(CURRENT_SCHEMA_VERSION + 1, inspector.inspect(backup.path).userVersion)
        BundledSQLiteDriver().open(backup.path).use { connection ->
            connection.prepare("SELECT value FROM legacy_marker").use { statement ->
                assertTrue(statement.step())
                assertEquals("kept in backup", statement.getText(0))
            }
        }
    }

    @Test
    fun a_failed_backup_blocks_recreating_the_database() {
        val dbFile = File(tmp.root, "github_store.db")
        createIncompatibleNewerDatabase(dbFile)
        val original = dbFile.readBytes()

        val failingFiles = FailingBackupFiles(files)
        var opened = false
        val bootstrap =
            bootstrap(
                dbFile = dbFile,
                files = failingFiles,
                openDatabase = {
                    opened = true
                    error("Room must not open")
                },
            )
        bootstrap.openBlocking().close()

        val failure = assertIs<DatabaseGateState.Recoverable>(bootstrap.state.value).failure
        assertEquals(CURRENT_SCHEMA_VERSION + 1, failure.sourceVersion)
        assertIs<CompatibilityPlan.Recreate>(failure.plan)
        assertFalse(opened)
        assertTrue(failingFiles.deleted.isEmpty())
        assertContentEquals(original, dbFile.readBytes())
        assertTrue(backupDirs().isEmpty())
        assertFalse(File("${dbFile.path}.import").exists())
    }

    @Test
    fun a_failed_backup_blocks_migrating_an_older_database() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, 25).use { it.insertRows() }

        val failingFiles = FailingBackupFiles(files)
        var opened = false
        val bootstrap =
            bootstrap(
                dbFile = dbFile,
                files = failingFiles,
                openDatabase = {
                    opened = true
                    error("Room must not open")
                },
            )
        bootstrap.openBlocking().close()

        val failure = assertIs<DatabaseGateState.Recoverable>(bootstrap.state.value).failure
        assertTrue(bootstrap.isTemporarySession)
        assertEquals(25, failure.sourceVersion)
        assertIs<CompatibilityPlan.UpgradeFromOlder>(failure.plan)
        assertFalse(opened)
        assertTrue(failingFiles.deleted.isEmpty())
        assertEquals(25, inspector.inspect(dbFile.path).userVersion)
        assertEquals("1.0.0", installedVersionIn(dbFile))
    }

    @Test
    fun the_conversion_runs_on_the_startup_scope_not_the_calling_thread() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, CURRENT_SCHEMA_VERSION).use { it.insertRows() }

        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, STARTUP_THREAD) }
        val dispatcher = executor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val callerThread = Thread.currentThread().name
        try {
            val threads = linkedSetOf<String>()
            val recordingInspector =
                DatabaseFileInspector.inspectOnly { path ->
                    threads += Thread.currentThread().name
                    inspector.inspect(path)
                }
            val recordingFiles =
                object : DatabaseFileOperations by files {
                    override fun exists(path: String): Boolean {
                        threads += Thread.currentThread().name
                        return files.exists(path)
                    }
                }

            val database =
                bootstrap(
                    dbFile = dbFile,
                    scope = scope,
                    inspector = recordingInspector,
                    files = recordingFiles,
                    openDatabase = { path ->
                        threads += Thread.currentThread().name
                        buildDatabase(File(path))
                    },
                ).openBlocking()
            database.close()

            assertTrue(threads.isNotEmpty())
            assertTrue(threads.all { it.startsWith(STARTUP_THREAD) }, "conversion ran on $threads")
            assertFalse(callerThread in threads)
        } finally {
            scope.cancel()
            dispatcher.close()
            executor.shutdown()
        }
    }

    @Test
    fun constructing_the_bootstrap_does_no_database_work() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, CURRENT_SCHEMA_VERSION).use { it.insertRows() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var inspections = 0
        var opens = 0
        try {
            val bootstrap =
                bootstrap(
                    dbFile = dbFile,
                    scope = scope,
                    inspector =
                        DatabaseFileInspector.inspectOnly { path ->
                            inspections++
                            inspector.inspect(path)
                        },
                    openDatabase = { path ->
                        opens++
                        buildDatabase(File(path))
                    },
                )

            assertEquals(0, inspections)
            assertEquals(0, opens)

            val database = bootstrap.openBlocking()
            runBlocking { database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE) }
            database.close()
            assertEquals(1, inspections)
            assertEquals(1, opens)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun opening_twice_reuses_one_conversion_and_one_database() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, CURRENT_SCHEMA_VERSION).use { it.insertRows() }
        var inspections = 0
        var opens = 0
        val bootstrap =
            bootstrap(
                dbFile = dbFile,
                inspector =
                    DatabaseFileInspector.inspectOnly { path ->
                        inspections++
                        inspector.inspect(path)
                    },
                openDatabase = { path ->
                    opens++
                    buildDatabase(File(path))
                },
            )

        val first = bootstrap.openBlocking()
        val second = bootstrap.openBlocking()
        try {
            assertSame(first, second)
            assertEquals(1, inspections)
            assertEquals(1, opens)
        } finally {
            first.close()
        }
    }

    @Test
    fun a_current_database_is_opened_without_a_backup() {
        val dbFile = File(tmp.root, "github_store.db")
        DatabaseTestFixtures.openAtVersion(dbFile, CURRENT_SCHEMA_VERSION).use { it.insertRows() }

        val database = bootstrap(dbFile = dbFile).openBlocking()
        try {
            runBlocking {
                assertNotNull(database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE))
            }
        } finally {
            database.close()
        }

        assertTrue(backupDirs().isEmpty())
        assertFalse(File("${dbFile.path}.import").exists())
    }

    @Test
    fun a_corrupt_current_version_database_is_backed_up_and_recreated_on_open() {
        val dbFile = File(tmp.root, "github_store.db")
        createBrokenCurrentDatabase(dbFile)
        val bootstrap = bootstrap(dbFile = dbFile, openDatabase = failingOpens(2))

        val database = bootstrap.openBlocking()
        try {
            val notice = assertNotNull(bootstrap.consumeRecoveryNotice())
            assertEquals(DatabaseRecoverySource.Outcome.STARTED_EMPTY, notice.outcome)
            assertEquals(onlyBackupDir().path, notice.backupPath)
            assertNull(bootstrap.consumeRecoveryNotice())
            runBlocking {
                assertNull(database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE))
            }
        } finally {
            database.close()
        }

        assertEquals(CURRENT_SCHEMA_VERSION, inspector.inspect(dbFile.path).userVersion)
        assertEquals(
            CURRENT_SCHEMA_VERSION,
            inspector.inspect(File(onlyBackupDir(), dbFile.name).path).userVersion,
        )
    }

    @Test
    fun a_fresh_install_is_opened_without_a_backup() {
        val dbFile = File(tmp.root, "github_store.db")

        val database = bootstrap(dbFile = dbFile).openBlocking()
        try {
            runBlocking {
                assertNull(database.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE))
            }
        } finally {
            database.close()
        }

        assertTrue(backupDirs().isEmpty())
        assertEquals(CURRENT_SCHEMA_VERSION, inspector.inspect(dbFile.path).userVersion)
    }

    @Test
    fun gate_reports_preparing_then_ready() {
        val dbFile = File(tmp.root, "gate.db")
        val bootstrap = bootstrap(dbFile)

        assertIs<DatabaseGateState.Preparing>(bootstrap.state.value)
        bootstrap.openBlocking().close()
        assertIs<DatabaseGateState.Ready>(bootstrap.state.value)
        assertFalse(bootstrap.isTemporarySession)
    }

    @Test
    fun readonly_inspection_and_room_open_handle_uncheckpointed_wal() {
        val dbFile = File(tmp.root, "wal_leftover.db")
        val walFile = File("${dbFile.path}-wal")
        val shmFile = File("${dbFile.path}-shm")

        val writer = DatabaseTestFixtures.openAtVersion(dbFile, CURRENT_SCHEMA_VERSION)
        try {
            writer.execSQL("PRAGMA journal_mode = WAL")
            writer.execSQL("PRAGMA wal_autocheckpoint = 0")
            writer.insertRows()
            assertTrue(walFile.exists() && walFile.length() > 0L, "Expected uncheckpointed -wal file")

            val walCopy = File(tmp.root, "wal_copy.db")
            dbFile.copyTo(walCopy, overwrite = true)
            walFile.copyTo(File("${walCopy.path}-wal"), overwrite = true)
            if (shmFile.exists()) {
                shmFile.copyTo(File("${walCopy.path}-shm"), overwrite = true)
            }

            val withShmInventory = inspector.inspect(walCopy.path)
            assertFalse(withShmInventory.unreadable, "Expected readable inspection with -wal and -shm")
            assertEquals(CURRENT_SCHEMA_VERSION, withShmInventory.userVersion)

            val db = bootstrap(dbFile = walCopy).openBlocking()
            try {
                runBlocking {
                    assertNotNull(db.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE))
                }
            } finally {
                db.close()
            }

            val walOnlyCopy = File(tmp.root, "wal_only_copy.db")
            dbFile.copyTo(walOnlyCopy, overwrite = true)
            walFile.copyTo(File("${walOnlyCopy.path}-wal"), overwrite = true)

            val walOnlyInventory = inspector.inspect(walOnlyCopy.path)
            assertFalse(walOnlyInventory.unreadable, "Expected readable inspection with uncheckpointed -wal and no -shm")
            assertEquals(CURRENT_SCHEMA_VERSION, walOnlyInventory.userVersion)

            val walOnlyDb = bootstrap(dbFile = walOnlyCopy).openBlocking()
            try {
                runBlocking {
                    assertNotNull(walOnlyDb.installedAppDao.getAppByPackage(DatabaseTestFixtures.PACKAGE))
                }
            } finally {
                walOnlyDb.close()
            }
        } finally {
            writer.close()
        }
    }

    private fun bootstrap(
        dbFile: File,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        inspector: DatabaseFileInspector = this.inspector,
        files: DatabaseFileOperations = this.files,
        salvage: DatabaseSalvage =
            DatabaseSalvage(
                targetFactory = JvmDatabaseTargetFactory(),
                copier = SqliteTableCopier(::openBundledConnection),
                files = files,
            ),
        openDatabase: (String) -> AppDatabase = { path -> buildDatabase(File(path)) },
        reporter: DiagnosticReporter = NoOpDiagnosticReporter,
    ): DatabaseBootstrap =
        DatabaseBootstrap(
            scope = scope,
            databasePath = { dbFile.path },
            conversion =
                DatabaseConversion(
                    schema = DatabaseSchema.CURRENT,
                    inspector = inspector,
                    files = files,
                    backupRoot = backupRoot.path,
                    salvage = salvage,
                ),
            openDatabase = openDatabase,
            openTemporary = ::buildTemporaryDatabase,
            notices = RecoveryNoticeStore(files),
            reporter = reporter,
        )

    // Room keeps the native connection that failed schema validation open, and on Windows that lock
    // survives close, so these opens fail before the live file is opened at all.
    private fun failingOpens(count: Int): (String) -> AppDatabase {
        var opens = 0
        return { path ->
            opens += 1
            if (opens <= count) error("Room refused to open the database")
            buildDatabase(File(path))
        }
    }

    private fun installedVersionIn(file: File): String =
        BundledSQLiteDriver().open(file.path).use { connection ->
            connection.prepare("SELECT installedVersion FROM installed_apps").use { statement ->
                assertTrue(statement.step())
                statement.getText(0)
            }
        }

    private fun createCompatibleNewerDatabase(dbFile: File) {
        DatabaseTestFixtures.openAtVersion(dbFile, CURRENT_SCHEMA_VERSION).use { connection ->
            connection.insertRows()
            connection.execSQL("ALTER TABLE installed_apps ADD COLUMN futureColumn TEXT DEFAULT 'future'")
            connection.execSQL("PRAGMA user_version = ${CURRENT_SCHEMA_VERSION + 1}")
        }
    }

    private fun createIncompatibleNewerDatabase(dbFile: File) {
        BundledSQLiteDriver().open(dbFile.path).use { connection ->
            connection.execSQL("CREATE TABLE installed_apps (packageName TEXT)")
            connection.execSQL("CREATE TABLE legacy_marker (value TEXT)")
            connection.execSQL("INSERT INTO legacy_marker VALUES ('kept in backup')")
            connection.execSQL("PRAGMA user_version = ${CURRENT_SCHEMA_VERSION + 1}")
        }
    }

    private fun createBrokenCurrentDatabase(dbFile: File) {
        BundledSQLiteDriver().open(dbFile.path).use { connection ->
            connection.execSQL("CREATE TABLE broken (id INTEGER)")
            connection.execSQL("PRAGMA user_version = $CURRENT_SCHEMA_VERSION")
        }
    }

    private fun SQLiteConnection.addSnapshotColumns() {
        execSQL("ALTER TABLE seen_repos ADD COLUMN stargazersCount INTEGER DEFAULT NULL")
        execSQL("ALTER TABLE seen_repos ADD COLUMN platformNames TEXT DEFAULT NULL")
        execSQL("ALTER TABLE seen_repos ADD COLUMN latestReleaseTag TEXT DEFAULT NULL")
        execSQL("ALTER TABLE seen_repos ADD COLUMN visitKey TEXT DEFAULT NULL")
        execSQL("ALTER TABLE favorite_repos ADD COLUMN stargazersCount INTEGER DEFAULT NULL")
        execSQL("ALTER TABLE favorite_repos ADD COLUMN platformNames TEXT DEFAULT NULL")
        execSQL("ALTER TABLE starred_repos ADD COLUMN platformNames TEXT DEFAULT NULL")
    }

    private fun backupDirs(): List<File> = backupRoot.listFiles()?.toList().orEmpty()

    private fun onlyBackupDir(): File = backupDirs().single()

    private class FailingBackupFiles(
        private val delegate: DatabaseFileOperations,
    ) : DatabaseFileOperations {
        val deleted = mutableListOf<String>()

        override fun exists(path: String): Boolean = delegate.exists(path)

        override fun copyBackup(
            path: String,
            backupRoot: String,
        ): String? = null

        override fun delete(path: String) {
            deleted += path
            delegate.delete(path)
        }

        override fun replace(
            fromPath: String,
            toPath: String,
        ) = delegate.replace(fromPath, toPath)
    }

    private companion object {
        const val STARTUP_THREAD = "db-startup"

        // Fields of the SQLite file header and of the first page, which is the root of the table list.
        const val PAGE_SIZE_OFFSET = 16
        const val LAST_LIST_PAGE_OFFSET = 108
    }
}
