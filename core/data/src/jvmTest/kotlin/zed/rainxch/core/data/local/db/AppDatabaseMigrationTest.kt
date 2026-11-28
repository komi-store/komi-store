package zed.rainxch.core.data.local.db

import androidx.sqlite.execSQL
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.PACKAGE
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.REPO_ID
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.insertRows
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.openAtVersion
import zed.rainxch.core.data.local.db.compat.SqliteSchemaInspector
import zed.rainxch.core.data.local.db.compat.openJvmConnection
import zed.rainxch.core.data.local.db.entities.UpdateFenceEntity
import zed.rainxch.core.domain.model.installation.InstallSource
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppDatabaseMigrationTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val exportedVersions = DatabaseTestFixtures.exportedVersions

    private val latestVersion = exportedVersions.last()

    private companion object {
        // DB23 introduced the old revision column, so the exported DB25 carries it.
        const val REVISION_COLUMN_VERSION = 23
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
                if (version >= REVISION_COLUMN_VERSION) {
                    connection.execSQL(
                        "UPDATE installed_apps SET updateStateRevision = $SEEDED_REVISION",
                    )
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
                            assertNull(app.updateMetadataJson, "v$version updateMetadataJson")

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

            val expectedFence = if (version >= REVISION_COLUMN_VERSION) SEEDED_REVISION else null
            assertEquals(expectedFence, fenceRevision, "v$version fence revision")

            val schema = SqliteSchemaInspector(::openJvmConnection).inspect(file.path)
            assertTrue("update_fences" in schema.tables, "v$version update_fences table")
            assertFalse(
                "updateStateRevision" in schema.tables.getValue("installed_apps"),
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
                    assertNull(db.updateFenceDao.revisionOf(PACKAGE))
                    db.updateFenceDao.ensure(UpdateFenceEntity(PACKAGE))
                    assertEquals(0L, db.updateFenceDao.revisionOf(PACKAGE))
                }
            } finally {
                db.close()
            }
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
}
