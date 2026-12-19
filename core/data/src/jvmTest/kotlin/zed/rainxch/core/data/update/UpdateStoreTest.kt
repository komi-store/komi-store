package zed.rainxch.core.data.update

import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.inMemoryDatabase
import zed.rainxch.core.data.repository.testApp
import zed.rainxch.core.data.repository.testAsset
import zed.rainxch.core.data.repository.testRelease
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.update.UpdateVerdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateStoreTest {
    @Test
    fun a_snapshot_reads_the_row_and_its_revision_together() =
        withStore { store, db ->
            val app = testApp()
            db.installedAppDao.insertApp(app)
            db.updateFenceDao.advance(app.packageName, expectedRevision = 0)

            val snapshot = assertNotNull(store.snapshot(app.packageName))

            assertEquals(app.packageName, snapshot.app.packageName)
            assertEquals(1L, snapshot.revision)
        }

    @Test
    fun a_second_write_with_the_same_revision_is_rejected() =
        withStore { store, db ->
            val app = testApp()
            db.installedAppDao.insertApp(app)
            val match = releaseMatch()
            val outcome =
                UpdateCheckResult(
                    availability = UpdateAvailability.UpdateAvailable,
                    reason = UpdateReason.VERSION_ADVANCED,
                )
            val write =
                UpdateWrite.Known(
                    match = match,
                    verdict = updateAvailableVerdict(),
                    outcome = outcome,
                )
            val snapshot = assertNotNull(store.snapshot(app.packageName))

            assertTrue(store.commit(snapshot, write, VariantReport.Observed(wasLost = false)))
            assertFalse(store.commit(snapshot, write, VariantReport.Observed(wasLost = false)))

            val row = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))
            assertTrue(row.isUpdateAvailable)
            assertEquals("2.0.0", row.latestVersion)
            assertEquals(outcome, UpdateCheckMetadataCodec.decode(assertNotNull(row.updateCheckMetadataJson)))
        }

    @Test
    fun a_stale_cas_does_not_clear_the_skipped_tag() =
        withStore { store, db ->
            val app = testApp().copy(skippedReleaseTag = "1.5.0")
            db.installedAppDao.insertApp(app)
            db.updateFenceDao.advance(app.packageName, expectedRevision = 0)
            val stale = UpdateSnapshot(app = app, revision = 0)

            assertFalse(
                store.commit(
                    stale,
                    UpdateWrite.Known(
                        match = releaseMatch(),
                        verdict = updateAvailableVerdict().copy(skipBecameStale = true),
                        outcome =
                            UpdateCheckResult(
                                availability = UpdateAvailability.UpdateAvailable,
                                reason = UpdateReason.VERSION_ADVANCED,
                            ),
                    ),
                    VariantReport.Observed(wasLost = false),
                ),
            )

            val row = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertEquals("1.5.0", row.skippedReleaseTag)
            assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))
        }

    @Test
    fun a_stale_unmatched_cas_does_not_clear_a_newer_winner() =
        withStore { store, db ->
            val app =
                testApp().copy(
                    latestVersion = "9.9.9",
                    latestReleaseId = 900L,
                    isUpdateAvailable = true,
                )
            db.installedAppDao.insertApp(app)
            db.updateFenceDao.advance(app.packageName, expectedRevision = 0)
            // A newer check won the fence between this snapshot and its clear.
            val stale = UpdateSnapshot(app = app, revision = 0)

            assertFalse(store.commit(stale, UpdateWrite.Unmatched, VariantReport.Keep))

            val row = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertTrue(row.isUpdateAvailable)
            assertEquals("9.9.9", row.latestVersion)
            assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))
        }

    @Test
    fun an_unverified_outcome_only_updates_check_metadata() =
        withStore { store, db ->
            val app =
                testApp().copy(
                    latestVersion = "1.0.0",
                    latestAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                    skippedReleaseTag = "1.5.0",
                )
            db.installedAppDao.insertApp(app)
            val outcome =
                UpdateCheckResult(
                    availability = UpdateAvailability.Unknown(emptyList()),
                    reason = UpdateReason.INSUFFICIENT_EVIDENCE,
                )
            val snapshot = assertNotNull(store.snapshot(app.packageName))

            assertTrue(store.commit(snapshot, UpdateWrite.Unverified(outcome), VariantReport.Keep))

            val row = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertEquals("1.0.0", row.latestVersion)
            assertEquals("sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4", row.latestAssetDigest)
            assertEquals("1.5.0", row.skippedReleaseTag)
            assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))
            assertEquals(outcome, UpdateCheckMetadataCodec.decode(assertNotNull(row.updateCheckMetadataJson)))
        }

    @Test
    fun a_commit_for_a_deleted_row_writes_nothing_and_creates_no_fence() =
        withStore { store, db ->
            val app = testApp()
            db.installedAppDao.insertApp(app)
            val snapshot = assertNotNull(store.snapshot(app.packageName))
            db.installedAppDao.deleteByPackageName(app.packageName)

            assertFalse(
                store.commit(
                    snapshot,
                    UpdateWrite.Known(
                        match = releaseMatch(),
                        verdict = updateAvailableVerdict(),
                        outcome =
                            UpdateCheckResult(
                                availability = UpdateAvailability.UpdateAvailable,
                                reason = UpdateReason.VERSION_ADVANCED,
                            ),
                    ),
                    VariantReport.Observed(wasLost = false),
                ),
            )

            assertNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertNull(db.updateFenceDao.storedRevision(app.packageName))
        }

    @Test
    fun committing_a_proven_digest_rebinds_tag_and_every_provenance_field_atomically() =
        withStore { store, db ->
            val app =
                testApp().copy(
                    installedReleaseId = 150L,
                    installedAssetId = 1500L,
                    installedAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                    installedReleasePublishedAt = "2026-09-01T00:00:00Z",
                )
            db.installedAppDao.insertApp(app)
            val write =
                UpdateWrite.Known(
                    match = provenReleaseMatch(),
                    verdict = updateAvailableVerdict(),
                    outcome = updateAvailableResult(),
                    provenDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                )
            val snapshot = assertNotNull(store.snapshot(app.packageName))

            assertTrue(store.commit(snapshot, write, VariantReport.Observed(wasLost = false)))

            val rebound = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertEquals("2.0.0", rebound.installedVersion)
            assertEquals(200L, rebound.installedReleaseId)
            assertEquals(2000L, rebound.installedAssetId)
            assertEquals("sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4", rebound.installedAssetDigest)
            assertEquals("2026-10-01T00:00:00Z", rebound.installedReleasePublishedAt)
            assertTrue(assertNotNull(rebound.boundAt) > 0L)
            assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))

            // A commit that loses the compare-and-set leaves every one of those fields alone.
            val loser =
                testApp(packageName = "com.example.lost").copy(
                    installedReleaseId = 150L,
                    installedAssetId = 1500L,
                    installedAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                    installedReleasePublishedAt = "2026-09-01T00:00:00Z",
                )
            db.installedAppDao.insertApp(loser)
            db.updateFenceDao.advance(loser.packageName, expectedRevision = 0)
            val stale = UpdateSnapshot(app = loser, revision = 0)

            assertFalse(store.commit(stale, write, VariantReport.Observed(wasLost = false)))

            val untouched = assertNotNull(db.installedAppDao.getAppByPackage(loser.packageName))
            assertEquals("1.0.0", untouched.installedVersion)
            assertEquals(150L, untouched.installedReleaseId)
            assertEquals(1500L, untouched.installedAssetId)
            assertEquals("sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4", untouched.installedAssetDigest)
            assertEquals("2026-09-01T00:00:00Z", untouched.installedReleasePublishedAt)
            assertNull(untouched.boundAt)
            assertNull(untouched.latestVersion)
            assertEquals(1L, db.updateFenceDao.revisionOf(loser.packageName))
        }

    @Test
    fun disabling_update_checks_rejects_an_in_flight_commit() =
        withStore { store, db ->
            val app = testApp()
            db.installedAppDao.insertApp(app)
            val snapshot = assertNotNull(store.snapshot(app.packageName))

            // The user switches checks off between the snapshot and the commit.
            db.installedAppDao.updateUpdateCheckEnabled(app.packageName, false)

            assertFalse(
                store.commit(
                    snapshot,
                    UpdateWrite.Known(
                        match = releaseMatch(),
                        verdict = updateAvailableVerdict(),
                        outcome = updateAvailableResult(),
                    ),
                    VariantReport.Observed(wasLost = false),
                ),
            )

            val row = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertFalse(row.updateCheckEnabled)
            assertFalse(row.isUpdateAvailable)
            assertNull(row.latestVersion)
            assertEquals(0L, db.updateFenceDao.revisionOf(app.packageName))
        }

    @Test
    fun a_kept_variant_report_leaves_the_stored_staleness_alone() =
        withStore { store, db ->
            val app = testApp().copy(preferredVariantStale = true)
            db.installedAppDao.insertApp(app)

            val snapshot = assertNotNull(store.snapshot(app.packageName))
            assertTrue(
                store.commit(
                    snapshot,
                    UpdateWrite.Known(
                        match = releaseMatch(),
                        verdict = updateAvailableVerdict(),
                        outcome =
                            UpdateCheckResult(
                                availability = UpdateAvailability.UpdateAvailable,
                                reason = UpdateReason.VERSION_ADVANCED,
                            ),
                    ),
                    VariantReport.Keep,
                ),
            )

            assertTrue(db.installedAppDao.getAppByPackage(app.packageName)!!.preferredVariantStale)
        }

    @Test
    fun an_observed_variant_report_writes_the_staleness() =
        withStore { store, db ->
            val app = testApp().copy(preferredVariantStale = true)
            db.installedAppDao.insertApp(app)

            val snapshot = assertNotNull(store.snapshot(app.packageName))
            assertTrue(
                store.commit(
                    snapshot,
                    UpdateWrite.Known(
                        match = releaseMatch(),
                        verdict = updateAvailableVerdict(),
                        outcome =
                            UpdateCheckResult(
                                availability = UpdateAvailability.UpdateAvailable,
                                reason = UpdateReason.VERSION_ADVANCED,
                            ),
                    ),
                    VariantReport.Observed(wasLost = false),
                ),
            )

            assertFalse(db.installedAppDao.getAppByPackage(app.packageName)!!.preferredVariantStale)
        }

    @Test
    fun an_update_state_write_advances_the_fence_and_rewrites_inside_one_transaction() =
        withStore { store, db ->
            val app = testApp()
            db.installedAppDao.insertApp(app)

            store.writeUpdateState(app.packageName) {
                db.installedAppDao.updateInstalledVersion(
                    packageName = app.packageName,
                    installedVersion = "1.0.1",
                    installedVersionName = "1.0.1",
                    installedVersionCode = 101L,
                    isUpdateAvailable = false,
                )
            }

            assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))
            assertEquals("1.0.1", db.installedAppDao.getAppByPackage(app.packageName)!!.installedVersion)
        }

    @Test
    fun a_row_rewrite_writes_the_transform_of_the_row_it_reads() =
        withStore { store, db ->
            val app = testApp()
            db.installedAppDao.insertApp(app)

            assertTrue(store.rewriteRow(app.packageName) { current -> current.copy(appName = "Renamed") })

            assertEquals("Renamed", db.installedAppDao.getAppByPackage(app.packageName)!!.appName)
            assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))
        }

    @Test
    fun delete_removes_the_row_and_the_fence_together() =
        withStore { store, db ->
            val app = testApp()
            db.installedAppDao.insertApp(app)
            db.updateFenceDao.advance(app.packageName, expectedRevision = 0)

            store.delete(app.packageName)

            assertNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertEquals(0L, db.updateFenceDao.revisionOf(app.packageName))
        }

    private fun updateAvailableVerdict(): UpdateVerdict.Decision =
        UpdateVerdict.Decision(
            isUpdateAvailable = true,
            skipBecameStale = false,
            codesAlreadyMatch = false,
            deviceRunsMatchedRelease = false,
        )

    @Test
    fun marking_a_failed_check_updates_the_time_and_the_fence() =
        withStore { store, db ->
            val app = testApp()
            db.installedAppDao.insertApp(app)

            store.markChecked(app.packageName)

            assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))
            assertTrue(
                (db.installedAppDao.getAppByPackage(app.packageName)?.lastCheckedAt ?: 0L) >
                    app.lastCheckedAt,
            )
        }

    private fun releaseMatch(): ReleaseMatch {
        val release = testRelease(id = 200L, tag = "2.0.0", publishedAt = "2026-10-01T00:00:00Z")
        return ReleaseMatch(release, release.assets.single())
    }

    private fun provenReleaseMatch(): ReleaseMatch {
        val release =
            testRelease(
                id = 200L,
                tag = "2.0.0",
                publishedAt = "2026-10-01T00:00:00Z",
                assets =
                    listOf(
                        testAsset(
                            id = 2000L,
                            tag = "2.0.0",
                            digest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                        ),
                    ),
            )
        return ReleaseMatch(release, release.assets.single())
    }

    private fun updateAvailableResult(): UpdateCheckResult =
        UpdateCheckResult(
            availability = UpdateAvailability.UpdateAvailable,
            reason = UpdateReason.VERSION_ADVANCED,
        )

    private fun withStore(block: suspend (UpdateStore, AppDatabase) -> Unit) =
        runBlocking {
            val db = inMemoryDatabase()
            try {
                block(UpdateStore(db), db)
            } finally {
                db.close()
            }
        }
}
