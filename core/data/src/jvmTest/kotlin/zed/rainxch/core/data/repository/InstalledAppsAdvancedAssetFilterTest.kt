package zed.rainxch.core.data.repository

import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.inMemoryDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InstalledAppsAdvancedAssetFilterTest {
    @Test
    fun the_asset_filter_picks_the_matching_asset_in_the_latest_release() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(
                testApp(installed = "1.0.0", installedCode = 100L).copy(
                    assetFilterRegex = ".*-sideload\\.apk$",
                    fallbackToOlderReleases = false,
                ),
            )
            val release =
                testRelease(
                    id = 300L,
                    tag = "3.0.0",
                    publishedAt = NOV_1,
                    assets =
                        listOf(
                            testAsset(id = 3001L, tag = "3.0.0", name = "app.apk"),
                            testAsset(id = 3002L, tag = "3.0.0", name = "app-sideload.apk"),
                        ),
                )

            val updated = repo.checkForUpdatesWithReleases(PKG, listOf(release))

            assertTrue(updated)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertEquals("3.0.0", row.latestVersion)
            assertEquals(3002L, row.latestAssetId)
            assertEquals("app-sideload.apk", row.latestAssetName)
        }

    @Test
    fun the_asset_filter_can_fall_back_to_an_older_matching_release() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(
                testApp(installed = "1.0.0", installedCode = 100L).copy(
                    assetFilterRegex = ".*-sideload\\.apk$",
                    fallbackToOlderReleases = true,
                ),
            )
            val newer =
                testRelease(
                    id = 300L,
                    tag = "3.0.0",
                    publishedAt = NOV_1,
                    assets = listOf(testAsset(id = 3001L, tag = "3.0.0", name = "app.apk")),
                )
            val older =
                testRelease(
                    id = 200L,
                    tag = "2.0.0",
                    publishedAt = OCT_1,
                    assets = listOf(testAsset(id = 2002L, tag = "2.0.0", name = "app-sideload.apk")),
                )

            val updated = repo.checkForUpdatesWithReleases(PKG, listOf(newer, older))

            assertTrue(updated)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertEquals("2.0.0", row.latestVersion)
            assertEquals(2002L, row.latestAssetId)
            assertEquals("app-sideload.apk", row.latestAssetName)
        }

    @Test
    fun the_asset_filter_does_not_fall_back_when_the_flag_is_off() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(
                testApp(installed = "1.0.0", installedCode = 100L).copy(
                    assetFilterRegex = ".*-sideload\\.apk$",
                    fallbackToOlderReleases = false,
                ),
            )
            val newer =
                testRelease(
                    id = 300L,
                    tag = "3.0.0",
                    publishedAt = NOV_1,
                    assets = listOf(testAsset(id = 3001L, tag = "3.0.0", name = "app.apk")),
                )
            val older =
                testRelease(
                    id = 200L,
                    tag = "2.0.0",
                    publishedAt = OCT_1,
                    assets = listOf(testAsset(id = 2002L, tag = "2.0.0", name = "app-sideload.apk")),
                )

            val updated = repo.checkForUpdatesWithReleases(PKG, listOf(newer, older))

            assertFalse(updated)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertNull(row.latestVersion)
            assertNull(row.latestAssetId)
            assertFalse(row.isUpdateAvailable)
        }

    private fun withRepo(block: suspend (InstalledAppsRepositoryImpl, AppDatabase) -> Unit) =
        runBlocking {
            val db = inMemoryDatabase()
            try {
                block(testRepository(db), db)
            } finally {
                db.close()
            }
        }

    private companion object {
        const val PKG = "com.example.app"
        const val OCT_1 = "2026-10-01T00:00:00Z"
        const val NOV_1 = "2026-11-01T00:00:00Z"
    }
}
