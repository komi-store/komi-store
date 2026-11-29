package zed.rainxch.core.data.local.db

import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.PACKAGE
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.inMemoryDatabase
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.installedAppRow
import zed.rainxch.core.data.local.db.entities.UpdateFenceEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateFenceDaoTest {
    @Test
    fun a_package_without_a_fence_reads_revision_zero() =
        withDatabase { db ->
            assertEquals(0L, db.updateFenceDao.revisionOf(PACKAGE))
        }

    @Test
    fun reading_a_revision_never_creates_a_fence_row() =
        withDatabase { db ->
            db.updateFenceDao.revisionOf(PACKAGE)
            db.updateFenceDao.revisionOf("other.app")

            assertNull(db.updateFenceDao.storedRevision(PACKAGE))
            assertNull(db.updateFenceDao.storedRevision("other.app"))
        }

    @Test
    fun advance_creates_the_fence_at_revision_one() =
        withDatabase { db ->
            assertTrue(db.updateFenceDao.advance(PACKAGE, expectedRevision = 0))
            assertEquals(1L, db.updateFenceDao.revisionOf(PACKAGE))
        }

    @Test
    fun advancing_a_seeded_zero_revision_fence_moves_it_to_one() =
        withDatabase { db ->
            db.updateFenceDao.createIfMissing(UpdateFenceEntity(PACKAGE, revision = 0))

            assertTrue(db.updateFenceDao.advance(PACKAGE, expectedRevision = 0))
            assertEquals(1L, db.updateFenceDao.revisionOf(PACKAGE))
        }

    @Test
    fun advance_only_matches_the_revision_it_read() =
        withDatabase { db ->
            db.updateFenceDao.advance(PACKAGE, expectedRevision = 0)

            assertFalse(db.updateFenceDao.advance(PACKAGE, expectedRevision = 0))
            assertEquals(1L, db.updateFenceDao.revisionOf(PACKAGE))
            assertTrue(db.updateFenceDao.advance(PACKAGE, expectedRevision = 1))
            assertEquals(2L, db.updateFenceDao.revisionOf(PACKAGE))
        }

    @Test
    fun advance_cannot_resurrect_a_deleted_fence() =
        withDatabase { db ->
            db.updateFenceDao.advance(PACKAGE, expectedRevision = 0)
            db.updateFenceDao.delete(PACKAGE)

            assertFalse(db.updateFenceDao.advance(PACKAGE, expectedRevision = 1))
            assertEquals(0L, db.updateFenceDao.revisionOf(PACKAGE))
            assertNull(db.updateFenceDao.storedRevision(PACKAGE))
        }

    @Test
    fun an_install_fact_advances_the_fence_unconditionally() =
        withDatabase { db ->
            db.updateFenceDao.advance(PACKAGE, expectedRevision = 0)

            assertTrue(db.updateFenceDao.advanceForInstall(PACKAGE))
            assertEquals(2L, db.updateFenceDao.revisionOf(PACKAGE))
            assertFalse(db.updateFenceDao.advance(PACKAGE, expectedRevision = 1))
            assertEquals(2L, db.updateFenceDao.revisionOf(PACKAGE))
        }

    @Test
    fun an_install_fact_creates_a_missing_fence() =
        withDatabase { db ->
            assertTrue(db.updateFenceDao.advanceForInstall(PACKAGE))
            assertEquals(1L, db.updateFenceDao.revisionOf(PACKAGE))
        }

    @Test
    fun repeated_install_facts_move_a_missing_fence_from_zero_to_one_to_two() =
        withDatabase { db ->
            assertEquals(0L, db.updateFenceDao.revisionOf(PACKAGE))

            assertTrue(db.updateFenceDao.advanceForInstall(PACKAGE))
            assertEquals(1L, db.updateFenceDao.revisionOf(PACKAGE))

            assertTrue(db.updateFenceDao.advanceForInstall(PACKAGE))
            assertEquals(2L, db.updateFenceDao.revisionOf(PACKAGE))
        }

    @Test
    fun a_full_row_save_never_touches_the_fence() =
        withDatabase { db ->
            val app = installedAppRow()
            db.installedAppDao.insertApp(app)
            db.updateFenceDao.advance(app.packageName, expectedRevision = 0)

            db.installedAppDao.updateApp(app.copy(installedVersion = "1.0.1", isUpdateAvailable = true))

            assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))
            assertTrue(db.installedAppDao.getAppByPackage(app.packageName)!!.isUpdateAvailable)
        }

    @Test
    fun delete_removes_only_the_named_package() =
        withDatabase { db ->
            db.updateFenceDao.advance(PACKAGE, expectedRevision = 0)
            db.updateFenceDao.advance("other.app", expectedRevision = 0)

            db.updateFenceDao.delete(PACKAGE)

            assertEquals(0L, db.updateFenceDao.revisionOf(PACKAGE))
            assertNull(db.updateFenceDao.storedRevision(PACKAGE))
            assertEquals(1L, db.updateFenceDao.storedRevision("other.app"))
        }

    @Test
    fun adopting_a_proven_binding_writes_every_provenance_field() =
        withDatabase { db ->
            db.installedAppDao.insertApp(installedAppRow())

            db.installedAppDao.adoptInstalledBinding(
                packageName = PACKAGE,
                releaseId = 10L,
                assetId = 20L,
                digest = "sha256:aaaa",
                publishedAt = "2026-10-20T00:00:00Z",
                boundAt = 1_000L,
            )

            val row = db.installedAppDao.getAppByPackage(PACKAGE)!!
            assertEquals(10L, row.installedReleaseId)
            assertEquals(20L, row.installedAssetId)
            assertEquals("sha256:aaaa", row.installedAssetDigest)
            assertEquals("2026-10-20T00:00:00Z", row.installedReleasePublishedAt)
            assertEquals(1_000L, row.boundAt)
        }

    private fun withDatabase(block: suspend (AppDatabase) -> Unit) =
        runBlocking {
            val db = inMemoryDatabase()
            try {
                block(db)
            } finally {
                db.close()
            }
        }
}
