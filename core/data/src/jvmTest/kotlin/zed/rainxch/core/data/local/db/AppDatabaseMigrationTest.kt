package zed.rainxch.core.data.local.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.PACKAGE
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.REPO_ID
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.insertRows
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.openAtVersion
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.setStoredRevision
import zed.rainxch.core.data.local.db.compat.JvmDatabaseTargetFactory
import zed.rainxch.core.data.local.db.compat.SqliteSchemaInspector
import zed.rainxch.core.data.local.db.compat.openBundledConnection
import zed.rainxch.core.domain.model.installation.InstallSource
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppDatabaseMigrationTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val exportedVersions = DatabaseTestFixtures.exportedVersions

    private val latestVersion = exportedVersions.last()

    // A fresh DB26 is the declared shape, so equality also proves that a migrated table carries no
    // leftover column from an earlier schema.
    private val declaredInstalledAppColumns: Set<String> by lazy {
        val file = File(tmp.root, "fresh-v$latestVersion.db")
        JvmDatabaseTargetFactory().create(file.path)
        SqliteSchemaInspector(::openBundledConnection)
            .inspect(file.path)
            .tables
            .getValue("installed_apps")
    }

    private companion object {
        // The old revision column arrived with DB23, so the exported DB25 carries it.
        const val REVISION_COLUMN_VERSION = 23
        const val LAST_VERSION_WITH_REVISION = 25
        const val SEEDED_REVISION = 7L
    }

    @Test
    fun everyOlderVersionUpgradesWithoutLosingData() {
        // 10 never shipped. A database created at 10 lacks the DEFAULT 0 on fallbackToOlderReleases
        // that MIGRATION_9_10 adds, so it cannot pass schema validation at 11+.
        val versions = listOf(1, 2) + exportedVersions.filter { it < latestVersion && it != 10 }

        versions.forEach { version ->
            val file = File(tmp.root, "v$version.db")
            openAtVersion(file, version).use { connection ->
                connection.insertRows()
                if (version >= REVISION_COLUMN_VERSION && version <= LAST_VERSION_WITH_REVISION) {
                    connection.setStoredRevision(SEEDED_REVISION)
                }
            }

            val fenceRevision =
                buildDatabase(file).let { db ->
                    try {
                        runBlocking {
                            val app = assertNotNull(db.installedAppDao.getAppByPackage(PACKAGE), "v$version")
                            assertEquals("1.0.0", app.installedVersion, "v$version")
                            assertEquals(InstallSource.THIS_APP, app.installSource, "v$version")
                            assertNull(app.boundAt, "v$version boundAt")
                            assertNull(app.pendingInstallStartedAt, "v$version pendingInstallStartedAt")
                            assertNull(app.pendingInstallVersionCode, "v$version pendingInstallVersionCode")
                            assertTrue(app.detectAssetRebuildsInRelease, "v$version detectAssetRebuildsInRelease")
                            assertNull(app.updateCheckMetadataJson, "v$version updateCheckMetadataJson")

                            val favourite = assertNotNull(db.favoriteRepoDao.getFavoriteById(REPO_ID), "v$version")
                            assertEquals("repo", favourite.repoName, "v$version")

                            val history = db.updateHistoryDao.getHistoryForApp(PACKAGE).first()
                            assertEquals(listOf("1.0.0"), history.map { it.toVersion }, "v$version")

                            db.updateFenceDao.revisionOf(PACKAGE)
                        }
                    } finally {
                        db.close()
                    }
                }

            val expectedFence =
                if (version >= REVISION_COLUMN_VERSION && version <= LAST_VERSION_WITH_REVISION) {
                    SEEDED_REVISION
                } else {
                    0L
                }
            assertEquals(expectedFence, fenceRevision, "v$version fence revision")

            val schema = SqliteSchemaInspector(::openBundledConnection).inspect(file.path)
            assertTrue("update_fences" in schema.tables, "v$version update_fences table")
            val installedAppColumns = schema.tables.getValue("installed_apps")
            assertTrue(
                "updateCheckMetadataJson" in installedAppColumns,
                "v$version installed_apps lacks updateCheckMetadataJson",
            )
            assertEquals(
                declaredInstalledAppColumns,
                installedAppColumns,
                "v$version installed_apps columns",
            )
            assertFalse(
                "updateStateRevision" in installedAppColumns,
                "v$version installed_apps still carries updateStateRevision",
            )
        }
    }

    @Test
    fun a_database_without_a_revision_starts_the_fence_empty() {
        val file = File(tmp.root, "v21.db")
        openAtVersion(file, 21).use { it.insertRows() }

        buildDatabase(file).let { db ->
            try {
                runBlocking {
                    assertEquals(0L, db.updateFenceDao.revisionOf(PACKAGE))
                    assertNull(db.installedAppDao.getAppByPackage(PACKAGE)!!.updateCheckMetadataJson)
                }
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun migrating_a_pending_row_preserves_a_null_handoff_start_time() {
        listOf(21, LAST_VERSION_WITH_REVISION).forEach { version ->
            val file = File(tmp.root, "pending-v$version.db")
            openAtVersion(file, version).use { connection ->
                connection.insertRows()
                connection.execSQL(
                    "UPDATE installed_apps SET isPendingInstall = 1, installedAt = 1000 " +
                        "WHERE packageName = '$PACKAGE'",
                )
                if (version == LAST_VERSION_WITH_REVISION) {
                    connection.execSQL(
                        "UPDATE installed_apps SET pendingInstallStartedAt = NULL " +
                            "WHERE packageName = '$PACKAGE'",
                    )
                }
            }

            buildDatabase(file).let { db ->
                try {
                    runBlocking {
                        val app = assertNotNull(db.installedAppDao.getAppByPackage(PACKAGE), "v$version")
                        assertTrue(app.isPendingInstall, "v$version isPendingInstall")
                        assertNull(app.pendingInstallStartedAt, "v$version pendingInstallStartedAt")
                    }
                } finally {
                    db.close()
                }
            }
        }
    }

    @Test
    fun a_db25_without_installed_rows_starts_the_fence_empty() {
        val file = File(tmp.root, "v25-empty.db")
        openAtVersion(file, LAST_VERSION_WITH_REVISION).use { }

        buildDatabase(file).let { db ->
            try {
                runBlocking { assertEquals(0L, db.updateFenceDao.revisionOf(PACKAGE)) }
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun a_db25_row_with_revision_zero_seeds_a_zero_fence() {
        val file = File(tmp.root, "v25-zero.db")
        openAtVersion(file, LAST_VERSION_WITH_REVISION).use { connection ->
            connection.insertRows()
            connection.setStoredRevision(0L)
        }

        buildDatabase(file).let { db ->
            try {
                runBlocking { assertEquals(0L, db.updateFenceDao.revisionOf(PACKAGE)) }
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun a_db25_backfills_every_installed_row() {
        val packages = (1..3).map { "com.example.app$it" }
        val file = File(tmp.root, "v25-many.db")
        openAtVersion(file, LAST_VERSION_WITH_REVISION).use { connection ->
            connection.insertRows(packageNames = packages)
            packages.forEachIndexed { index, packageName ->
                connection.setStoredRevision(index + 1L, packageName)
            }
        }

        buildDatabase(file).let { db ->
            try {
                runBlocking {
                    packages.forEachIndexed { index, packageName ->
                        assertEquals(
                            index + 1L,
                            db.updateFenceDao.revisionOf(packageName),
                            "$packageName fence revision",
                        )
                        assertNotNull(
                            db.installedAppDao.getAppByPackage(packageName),
                            "$packageName row preserved",
                        )
                    }
                }
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun an_existing_fence_row_keeps_the_higher_revision() {
        val ahead = "com.example.ahead"
        val behind = "com.example.behind"
        val file = File(tmp.root, "v25-existing.db")
        openAtVersion(file, LAST_VERSION_WITH_REVISION).use { connection ->
            connection.insertRows(packageNames = listOf(ahead, behind))
            connection.setStoredRevision(3L, ahead)
            connection.setStoredRevision(5L, behind)
            connection.execSQL(
                "CREATE TABLE update_fences " +
                    "(packageName TEXT NOT NULL, revision INTEGER NOT NULL, PRIMARY KEY(packageName))",
            )
            connection.execSQL(
                "INSERT INTO update_fences (packageName, revision) VALUES ('$ahead', 9), ('$behind', 1)",
            )
        }

        buildDatabase(file).let { db ->
            try {
                runBlocking {
                    assertEquals(9L, db.updateFenceDao.revisionOf(ahead), "an ahead fence is kept")
                    assertEquals(5L, db.updateFenceDao.revisionOf(behind), "a behind fence is raised")
                }
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun a_rebuild_with_non_room_indexes_or_triggers_is_rejected() {
        val file = File(tmp.root, "v25-objects.db")
        openAtVersion(file, LAST_VERSION_WITH_REVISION).use { connection ->
            connection.insertRows()
            connection.execSQL("CREATE INDEX idx_installed_apps_name ON installed_apps(appName)")
            connection.execSQL(
                "CREATE TRIGGER trg_installed_apps_touch " +
                    "AFTER UPDATE ON installed_apps BEGIN SELECT 1; END",
            )
        }

        assertFails {
            val rejected = buildDatabase(file)
            try {
                runBlocking { rejected.installedAppDao.getTrackedPackageNames() }
            } finally {
                rejected.close()
            }
        }

        rawConnection(file).use { connection ->
            val objects = connection.sqliteMasterObjects()
            assertTrue("idx_installed_apps_name" in objects, "the index is still there")
            assertTrue("trg_installed_apps_touch" in objects, "the trigger is still there")
            assertTrue("updateStateRevision" in connection.columnNames("installed_apps"), "nothing was dropped")
            assertFalse("update_fences" in objects, "the fence table rolled back")
        }
    }

    @Test
    fun a_failed_migration_leaves_the_database_untouched() {
        val file = File(tmp.root, "v25-broken.db")
        openAtVersion(file, LAST_VERSION_WITH_REVISION).use { connection ->
            connection.insertRows()
            connection.setStoredRevision(SEEDED_REVISION)
            // A leftover from an interrupted rebuild makes the CREATE TABLE fail inside 25 -> 26.
            connection.execSQL("CREATE TABLE installed_apps_fence_rebuild (leftover INTEGER)")
        }

        assertFails {
            val broken = buildDatabase(file)
            try {
                runBlocking { broken.installedAppDao.getTrackedPackageNames() }
            } finally {
                broken.close()
            }
        }

        rawConnection(file).use { connection ->
            assertEquals(
                LAST_VERSION_WITH_REVISION,
                connection.prepare("PRAGMA user_version").use { statement ->
                    statement.step()
                    statement.getInt(0)
                },
                "the failed migration must not bump the version",
            )
            assertFalse("update_fences" in connection.sqliteMasterObjects(), "fence table rolled back")
            assertTrue("installed_apps_fence_rebuild" in connection.sqliteMasterObjects())
            assertTrue("updateStateRevision" in connection.columnNames("installed_apps"), "old column kept")
            assertEquals(
                1,
                connection.prepare("SELECT COUNT(*) FROM installed_apps").use { statement ->
                    statement.step()
                    statement.getInt(0)
                },
                "rows preserved",
            )
            assertEquals(
                SEEDED_REVISION,
                connection.prepare("SELECT updateStateRevision FROM installed_apps").use { statement ->
                    statement.step()
                    statement.getLong(0)
                },
                "the old revision value is preserved",
            )
        }
    }

    @Test
    fun the_migrated_fence_has_exactly_the_declared_columns() {
        val file = File(tmp.root, "v25-fence-shape.db")
        openAtVersion(file, LAST_VERSION_WITH_REVISION).use { it.insertRows() }

        buildDatabase(file).let { db ->
            try {
                runBlocking { db.updateFenceDao.revisionOf(PACKAGE) }
            } finally {
                db.close()
            }
        }

        rawConnection(file).use { connection ->
            val columns = connection.tableInfo("update_fences")
            assertEquals(setOf("packageName", "revision"), columns.keys)
            assertEquals(
                TableInfoColumn(type = "TEXT", notNull = true, primaryKeyPosition = 1),
                columns.getValue("packageName"),
            )
            assertEquals(
                TableInfoColumn(type = "INTEGER", notNull = true, primaryKeyPosition = 0),
                columns.getValue("revision"),
            )
        }
    }

    @Test
    fun downgradeRecreatesTheDatabase() {
        val file = File(tmp.root, "newer.db")
        openAtVersion(file, latestVersion).use { connection ->
            connection.insertRows()
            connection.execSQL("PRAGMA user_version = ${latestVersion + 1}")
        }

        val db = buildDatabase(file)
        try {
            runBlocking { assertNull(db.installedAppDao.getAppByPackage(PACKAGE)) }
        } finally {
            db.close()
        }
    }

    private fun rawConnection(file: File): SQLiteConnection = BundledSQLiteDriver().open(file.path)

    private fun SQLiteConnection.sqliteMasterObjects(): Set<String> =
        prepare("SELECT name FROM sqlite_master WHERE type IN ('index', 'trigger', 'table')").use { statement ->
            buildSet {
                while (statement.step()) add(statement.getText(0))
            }
        }

    private fun SQLiteConnection.columnNames(table: String): Set<String> =
        prepare("PRAGMA table_info($table)").use { statement ->
            buildSet {
                while (statement.step()) add(statement.getText(1))
            }
        }

    private fun SQLiteConnection.tableInfo(table: String): Map<String, TableInfoColumn> =
        prepare("PRAGMA table_info($table)").use { statement ->
            buildMap {
                while (statement.step()) {
                    put(
                        statement.getText(1),
                        TableInfoColumn(
                            type = statement.getText(2),
                            notNull = statement.getLong(3) == 1L,
                            primaryKeyPosition = statement.getLong(5).toInt(),
                        ),
                    )
                }
            }
        }

    private data class TableInfoColumn(
        val type: String,
        val notNull: Boolean,
        val primaryKeyPosition: Int,
    )
}
