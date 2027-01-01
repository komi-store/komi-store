@file:Suppress("FunctionNaming")

package zed.rainxch.core.data.local.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import zed.rainxch.core.data.local.db.compat.DatabaseSchema
import zed.rainxch.core.data.local.db.compat.SqliteSchemaInspector
import zed.rainxch.core.data.local.db.compat.openBundledReadOnlyConnection
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.model.installation.InstallSource
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class AndroidBundledDatabaseSmokeTest {
    @Test
    fun robolectric_opens_bundled_sqlite_database_and_handles_uncheckpointed_wal() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val dbFile = context.getDatabasePath("github_store.db")
            dbFile.parentFile?.mkdirs()
            cleanupDbFiles(dbFile)

            val entity = sampleInstalledApp()
            val firstDb = createDatabaseBootstrap(context).openBlocking()
            try {
                firstDb.installedAppDao.insertApp(entity)
                assertNotNull(firstDb.installedAppDao.getAppByPackage(entity.packageName))
            } finally {
                firstDb.close()
            }

            verifyWalReadOnlyInspection(dbFile, entity.packageName)

            val reopenedDb = createDatabaseBootstrap(context).openBlocking()
            try {
                val loaded = assertNotNull(reopenedDb.installedAppDao.getAppByPackage(entity.packageName))
                assertEquals("Bundled WAL App", loaded.appName)
            } finally {
                reopenedDb.close()
                cleanupDbFiles(dbFile)
            }
        }

    private fun verifyWalReadOnlyInspection(
        dbFile: File,
        packageName: String,
    ) {
        val walWriter = BundledSQLiteDriver().open(dbFile.absolutePath)
        try {
            walWriter.execSQL("PRAGMA journal_mode = WAL")
            walWriter.execSQL("PRAGMA wal_autocheckpoint = 0")
            walWriter.execSQL("UPDATE installed_apps SET appName = 'Bundled WAL App' WHERE packageName = '$packageName'")
            val walFile = File("${dbFile.absolutePath}-wal")
            assertTrue(walFile.exists() && walFile.length() > 0L, "Expected non-empty -wal file")

            val inventory = SqliteSchemaInspector(::openBundledReadOnlyConnection).inspect(dbFile.absolutePath)
            assertFalse(inventory.unreadable, "Read-only inspection failed on WAL database")
            assertEquals(DatabaseSchema.CURRENT.version, inventory.userVersion)
        } finally {
            walWriter.close()
        }
    }

    private fun sampleInstalledApp(): InstalledAppEntity =
        InstalledAppEntity(
            packageName = "com.example.bundled",
            repoId = 7L,
            repoName = "bundled-repo",
            repoOwner = "owner",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://github.com/owner/bundled-repo",
            installedVersion = "1.0.0",
            installedAssetName = null,
            installedAssetUrl = null,
            latestVersion = null,
            latestAssetName = null,
            latestAssetUrl = null,
            latestAssetSize = null,
            appName = "Bundled App",
            installSource = InstallSource.THIS_APP,
            signingFingerprint = null,
            installedAt = 1L,
            lastCheckedAt = 1L,
            lastUpdatedAt = 1L,
            isUpdateAvailable = false,
            systemArchitecture = "AARCH64",
            fileExtension = "apk",
            installedVersionCode = 10L,
        )

    private fun cleanupDbFiles(dbFile: File) {
        dbFile.delete()
        File("${dbFile.absolutePath}-wal").delete()
        File("${dbFile.absolutePath}-shm").delete()
    }
}
