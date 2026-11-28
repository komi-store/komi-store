package zed.rainxch.core.data.local.db

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.local.db.entities.UpdateFenceEntity
import zed.rainxch.core.domain.model.installation.InstallSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UpdateFenceDaoTest {
    private fun database(): AppDatabase =
        Room
            .inMemoryDatabaseBuilder<AppDatabase>()
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()

    @Test
    fun the_first_use_ensures_revision_zero() =
        runBlocking {
            val db = database()
            try {
                val dao = db.updateFenceDao
                assertNull(dao.revisionOf("test.app"))
                dao.ensure(UpdateFenceEntity("test.app"))
                dao.ensure(UpdateFenceEntity("test.app"))
                assertEquals(0L, dao.revisionOf("test.app"))
            } finally {
                db.close()
            }
        }

    @Test
    fun advance_only_matches_the_revision_it_read() =
        runBlocking {
            val db = database()
            try {
                val dao = db.updateFenceDao
                dao.ensure(UpdateFenceEntity("test.app"))

                assertEquals(1, dao.advance("test.app", expectedRevision = 0))
                assertEquals(1L, dao.revisionOf("test.app"))
                assertEquals(0, dao.advance("test.app", expectedRevision = 0))
                assertEquals(1L, dao.revisionOf("test.app"))
                assertEquals(1, dao.advance("test.app", expectedRevision = 1))
                assertEquals(2L, dao.revisionOf("test.app"))
            } finally {
                db.close()
            }
        }

    @Test
    fun an_install_fact_advances_the_fence_unconditionally() =
        runBlocking {
            val db = database()
            try {
                val dao = db.updateFenceDao
                dao.ensure(UpdateFenceEntity("test.app"))
                dao.advance("test.app", expectedRevision = 0)

                assertEquals(1, dao.advanceUnconditionally("test.app"))
                assertEquals(2L, dao.revisionOf("test.app"))
                assertEquals(0, dao.advance("test.app", expectedRevision = 1))
                assertEquals(2L, dao.revisionOf("test.app"))
            } finally {
                db.close()
            }
        }

    @Test
    fun a_full_row_save_never_touches_the_fence() =
        runBlocking {
            val db = database()
            try {
                val dao = db.installedAppDao
                val app = app()
                dao.insertApp(app)
                db.updateFenceDao.ensure(UpdateFenceEntity(app.packageName))
                db.updateFenceDao.advance(app.packageName, expectedRevision = 0)

                dao.updateApp(app.copy(installedVersion = "1.0.1", isUpdateAvailable = true))

                assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))
            } finally {
                db.close()
            }
        }

    private fun app(): InstalledAppEntity =
        InstalledAppEntity(
            packageName = "test.app",
            repoId = 42L,
            repoName = "repo",
            repoOwner = "owner",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://example.test/owner/repo",
            installedVersion = "1.0.0",
            installedAssetName = null,
            installedAssetUrl = null,
            latestVersion = null,
            latestAssetName = null,
            latestAssetUrl = null,
            latestAssetSize = null,
            appName = "App",
            installSource = InstallSource.THIS_APP,
            signingFingerprint = null,
            installedAt = 0L,
            lastCheckedAt = 0L,
            lastUpdatedAt = 0L,
            isUpdateAvailable = false,
            systemArchitecture = "AARCH64",
            fileExtension = "apk",
        )
}
