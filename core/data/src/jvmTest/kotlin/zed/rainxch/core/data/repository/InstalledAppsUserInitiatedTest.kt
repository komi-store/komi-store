package zed.rainxch.core.data.repository

import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.inMemoryDatabase
import zed.rainxch.core.data.scheduling.FakeWindowFetcher
import zed.rainxch.core.data.scheduling.WindowFetchResult
import zed.rainxch.core.domain.scheduling.TaskDemand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InstalledAppsUserInitiatedTest {
    @Test
    fun settings_triggered_immediate_rechecks_pass_user_initiated_true() =
        runBlocking {
            val db = inMemoryDatabase()
            try {
                db.installedAppDao.insertApp(testApp(PKG))
                val fetcher =
                    FakeWindowFetcher { _, _ ->
                        WindowFetchResult.Releases(
                            listOf(testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1)),
                        )
                    }
                val repo = testRepository(db = db, windowFetcher = fetcher)

                assertImmediateRecheckIsUserInitiated(fetcher) {
                    repo.setAssetFilter(PKG, null, false)
                }
                assertImmediateRecheckIsUserInitiated(fetcher) {
                    repo.setPreferredVariant(PKG, null, null, null, null, null)
                }
                assertImmediateRecheckIsUserInitiated(fetcher) {
                    repo.setDetectAssetRebuildsInRelease(PKG, true)
                }
                assertImmediateRecheckIsUserInitiated(fetcher) {
                    repo.setUpdateCheckEnabled(PKG, true)
                }
            } finally {
                db.close()
            }
        }

    @Test
    fun check_all_for_updates_defaults_to_normal_progress_and_not_user_initiated() =
        runBlocking {
            val db = inMemoryDatabase()
            try {
                db.installedAppDao.insertApp(testApp(PKG))
                val fetcher =
                    FakeWindowFetcher { _, _ ->
                        WindowFetchResult.Releases(
                            listOf(testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1)),
                        )
                    }
                val repo = testRepository(db = db, windowFetcher = fetcher)

                repo.checkAllForUpdates()

                assertEquals(1, fetcher.contexts.size)
                val context = fetcher.contexts.single()
                assertEquals(TaskDemand.NormalProgress, context.demand)
                assertFalse(context.userInitiated)
            } finally {
                db.close()
            }
        }

    private suspend fun assertImmediateRecheckIsUserInitiated(
        fetcher: FakeWindowFetcher,
        action: suspend () -> Unit,
    ) {
        val before = fetcher.contexts.size
        action()
        val newContexts = fetcher.contexts.drop(before)
        assertTrue(newContexts.isNotEmpty(), "the setting change must trigger an immediate recheck")
        assertTrue(newContexts.last().userInitiated, "setting-triggered recheck must be user-initiated")
    }

    private companion object {
        const val PKG = "com.example.app"
        const val OCT_1 = "2026-10-01T00:00:00Z"
    }
}
