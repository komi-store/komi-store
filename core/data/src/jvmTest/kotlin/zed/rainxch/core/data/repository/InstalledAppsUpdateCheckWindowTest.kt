package zed.rainxch.core.data.repository

import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.inMemoryDatabase
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.mappers.toDomain
import zed.rainxch.core.data.network.StreamDigestVerifier
import zed.rainxch.core.data.scheduling.FakeWindowFetcher
import zed.rainxch.core.data.scheduling.UpdateWindowFetcher
import zed.rainxch.core.data.scheduling.WindowFetchResult
import zed.rainxch.core.data.update.UpdateCheckMetadataCodec
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.update.RefreshedReleaseResult
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.network.DigestVerifier
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

// Every client points at a discard port, so no request leaves the machine. A fed list older than
// the stored latest asks GitHub and gets no answer here, after a few seconds of retries.
@Suppress("LargeClass")
class InstalledAppsUpdateCheckWindowTest {
    @Test
    fun resolve_tracked_release_propagates_a_network_failure_instead_of_reporting_no_release() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(testApp())

            var propagated = false
            try {
                repo.resolveTrackedRelease(PKG)
            } catch (_: Exception) {
                propagated = true
            }

            assertTrue(
                propagated,
                "a network failure must not be converted into 'NoReleaseFound' by resolveTrackedRelease",
            )
        }

    @Test
    fun a_staged_pending_path_survives_a_window_check_without_an_install_broadcast() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(testApp(installed = "1.0.0", installedCode = 100L))
            repo.stageInstall(
                packageName = PKG,
                path = "/tmp/staged-update.apk",
                version = "2.0.0",
                assetName = "app-2.0.0.apk",
                releaseId = 200L,
                assetId = 300L,
                releasePublishedAt = OCT_1,
                assetDigest = "sha256:8d906d61f92c9696387e566ecee255b733c79536074173a8eab915bad2d1fa28",
                versionCode = 200L,
            )

            repo.checkForUpdatesWithReleases(PKG, emptyList())

            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertEquals("/tmp/staged-update.apk", row.pendingInstallFilePath)
            assertTrue(row.isPendingInstall)
        }

    @Test
    fun a_fed_window_settles_the_stored_update_state() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(testApp(installed = "1.0.0", installedCode = 100L))

            val updated =
                repo.checkForUpdatesWithReleases(
                    PKG,
                    listOf(testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1)),
                )

            assertTrue(updated)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertTrue(row.isUpdateAvailable)
            assertEquals("2.0.0", row.latestVersion)
            assertEquals("https://example.test/2.0.0/app.apk", row.latestAssetUrl)
            assertEquals(200L, row.latestReleaseId)
            assertEquals(OCT_1, row.latestReleasePublishedAt)
            assertTrue(row.lastCheckedAt > 0L)
        }

    @Test
    fun a_stale_skipped_tag_is_cleared_through_the_gateway_store() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(
                testApp(installed = "1.0.0", installedCode = 100L).copy(skippedReleaseTag = "1.5.0"),
            )

            val updated =
                repo.checkForUpdatesWithReleases(
                    PKG,
                    listOf(testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1)),
                )

            assertTrue(updated)
            assertNull(db.installedAppDao.getAppByPackage(PKG)!!.skippedReleaseTag)
        }

    @Test
    fun a_window_the_device_already_runs_clears_a_stale_report() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(
                testApp(installed = "2.0.0", installedCode = 200L).copy(
                    latestVersion = "2.0.0",
                    latestVersionCode = 200L,
                    isUpdateAvailable = true,
                ),
            )

            val updated =
                repo.checkForUpdatesWithReleases(
                    PKG,
                    listOf(testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1)),
                )

            assertFalse(updated)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertFalse(row.isUpdateAvailable)
            assertEquals("2.0.0", row.latestVersion)
        }

    @Test
    fun an_empty_window_changes_nothing() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(
                testApp().copy(latestVersion = "9.9.9", isUpdateAvailable = true, lastCheckedAt = 7L),
            )

            assertTrue(repo.checkForUpdatesWithReleases(PKG, emptyList()))

            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertTrue(row.isUpdateAvailable)
            assertEquals("9.9.9", row.latestVersion)
            assertEquals(7L, row.lastCheckedAt)
        }

    @Test
    fun an_empty_window_preserves_a_stored_unknown_outcome() =
        withRepo { repo, db ->
            // A rolling tag reads as a pre-release, so the fed window has to keep those.
            db.installedAppDao.insertApp(
                testApp(installed = "nightly", installedCode = 23L).copy(includePreReleases = true),
            )
            // The release carries no publish time, so the nightly comparison cannot be proved.
            val nightly = testRelease(id = 200L, tag = "nightly", publishedAt = "")

            val unknown = repo.checkForUpdatesWithReleasesResult(PKG, listOf(nightly))

            assertIs<UpdateAvailability.Unknown>(unknown.availability)
            assertEquals(UpdateReason.INSUFFICIENT_EVIDENCE, unknown.reason)

            val stillUnknown = repo.checkForUpdatesWithReleasesResult(PKG, emptyList())

            assertIs<UpdateAvailability.Unknown>(stillUnknown.availability)
            assertIs<UpdateAvailability.Unknown>(assertNotNull(repo.getUpdateCheckResult(PKG)).availability)
        }

    @Test
    fun clearing_pending_status_preserves_a_stored_unknown_outcome() =
        withRepo { repo, db ->
            // A rolling tag reads as a pre-release, so the fed window has to keep those.
            db.installedAppDao.insertApp(
                testApp(installed = "nightly", installedCode = 23L).copy(includePreReleases = true),
            )
            // The release carries no publish time, so the nightly comparison cannot be proved.
            val nightly = testRelease(id = 200L, tag = "nightly", publishedAt = "")

            val unknown = repo.checkForUpdatesWithReleasesResult(PKG, listOf(nightly))

            assertIs<UpdateAvailability.Unknown>(unknown.availability)
            assertEquals(UpdateReason.INSUFFICIENT_EVIDENCE, unknown.reason)

            // Clearing a pending flag rebuilds the row from the domain model, which has no typed
            // outcome of its own. The stored outcome must survive that full-row write.
            repo.updatePendingStatus(PKG, false)

            assertIs<UpdateAvailability.Unknown>(assertNotNull(repo.getUpdateCheckResult(PKG)).availability)
        }

    @Test
    fun skipping_a_release_clears_stale_available_metadata() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(testApp(installed = "1.0.0", installedCode = 100L))

            val updated =
                repo.checkForUpdatesWithReleases(
                    PKG,
                    listOf(testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1)),
                )

            assertTrue(updated)
            assertEquals(UpdateAvailability.UpdateAvailable, assertNotNull(repo.getUpdateCheckResult(PKG)).availability)

            repo.setSkippedReleaseTag(PKG, "2.0.0")

            assertNull(repo.getUpdateCheckResult(PKG))
            assertNull(assertNotNull(db.installedAppDao.getAppByPackage(PKG)).updateCheckMetadataJson)
        }

    @Test
    fun a_disabled_check_is_not_run_by_the_window() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(testApp().copy(updateCheckEnabled = false))

            assertFalse(
                repo.checkForUpdatesWithReleases(
                    PKG,
                    listOf(testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1)),
                ),
            )

            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertFalse(row.isUpdateAvailable)
            assertNull(row.latestVersion)
        }

    @Test
    fun a_disabled_check_still_settles_a_park_the_device_runs() =
        runBlocking {
            val parked = Files.createTempFile("komi-parked", ".apk").toFile()
            val installed = Files.createTempFile("komi-installed", ".apk").toFile()
            try {
                parked.writeText("build")
                installed.writeText("build")
                withRepo(
                    packageMonitor =
                        FakePackageMonitor(
                            testPackageInfo(
                                packageName = PKG,
                                versionName = "2.0.0",
                                versionCode = 200L,
                                apkPath = installed.path,
                            ),
                        ),
                    digestVerifier = StreamDigestVerifier,
                ) { repo, db ->
                    db.installedAppDao.insertApp(
                        testApp(packageName = PKG, installed = "1.0.0", installedCode = 100L)
                            .copy(
                                updateCheckEnabled = false,
                                isPendingInstall = true,
                                pendingInstallFilePath = parked.path,
                                pendingInstallVersion = "2.0.0",
                                pendingInstallAssetName = "app.apk",
                            ),
                    )

                    val updated = repo.checkForUpdates(PKG)

                    assertFalse(updated)
                    val row = db.installedAppDao.getAppByPackage(PKG)!!
                    assertFalse(row.isPendingInstall)
                    assertNull(row.pendingInstallFilePath)
                    assertEquals("2.0.0", row.installedVersion)
                    assertEquals(200L, row.installedVersionCode)
                    assertFalse(row.updateCheckEnabled)
                    assertNull(row.latestVersion)
                    assertFalse(parked.exists())
                }
            } finally {
                parked.delete()
                installed.delete()
            }
        }

    @Test
    fun a_window_without_this_apps_release_changes_nothing() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(
                testApp().copy(latestVersion = "9.9.9", isUpdateAvailable = true),
            )

            assertTrue(
                repo.checkForUpdatesWithReleases(
                    PKG,
                    listOf(
                        testRelease(
                            id = 200L,
                            tag = "2.0.0",
                            publishedAt = OCT_1,
                            assets = listOf(testAsset(id = 2000L, tag = "2.0.0", name = "release-notes.txt")),
                        ),
                    ),
                ),
            )

            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertTrue(row.isUpdateAvailable)
            assertEquals("9.9.9", row.latestVersion)
        }

    @Test
    fun a_refreshed_same_tag_without_installed_identity_does_not_report_update() =
        withRepo { repo, db ->
            // A rolling tag reuses one string across builds, so the newer timestamp alone would
            // report an update the refresh cannot prove.
            db.installedAppDao.insertApp(
                testApp(installed = "nightly", installedCode = 23L).copy(
                    latestVersion = "nightly",
                    latestReleaseId = 100L,
                    latestAssetId = 1000L,
                    latestAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                    latestReleasePublishedAt = OCT_24,
                    isUpdateAvailable = true,
                ),
            )
            val refreshed =
                testRelease(
                    id = 200L,
                    tag = "nightly",
                    publishedAt = OCT_26,
                    assets =
                        listOf(
                            testAsset(
                                id = 2000L,
                                tag = "nightly",
                                digest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                            ),
                        ),
                )

            val result = repo.recordRefreshedRelease(PKG, refreshed, refreshed.assets.single())

            val outcome = assertIs<RefreshedReleaseResult.Judged>(result).outcome
            assertFalse(outcome.isUpdateAvailable)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertFalse(row.isUpdateAvailable)
            // The pair the page shows is still recorded; only the update flag is withheld.
            assertEquals(200L, row.latestReleaseId)
            assertEquals(2000L, row.latestAssetId)
            assertEquals("sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437", row.latestAssetDigest)
        }

    @Test
    fun a_forced_selection_is_written_when_the_window_filter_rejects_it() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(
                testApp().copy(
                    assetFilterRegex = ".*-sideload\\.apk$",
                    fallbackToOlderReleases = false,
                ),
            )
            val release = testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1)

            // The generic check cannot resolve a pair from a window its filter rejects.
            assertFalse(repo.checkForUpdatesWithReleases(PKG, listOf(release)))
            assertNull(db.installedAppDao.getAppByPackage(PKG)!!.latestVersion)

            val result = repo.recordRefreshedRelease(PKG, release, release.assets.single())

            assertIs<RefreshedReleaseResult.Judged>(result)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertEquals("2.0.0", row.latestVersion)
            assertEquals(200L, row.latestReleaseId)
            assertEquals(release.assets.single().id, row.latestAssetId)
            assertTrue(row.isUpdateAvailable)
        }

    @Test
    fun a_refreshed_release_persists_the_release_and_asset_the_page_shows() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(testApp(installed = "1.0.0", installedCode = 100L))
            val release = testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1)
            val chosen =
                testAsset(
                    id = 77L,
                    tag = "2.0.0",
                    name = "app-universal.apk",
                )

            val result = repo.recordRefreshedRelease(PKG, release.copy(assets = release.assets + chosen), chosen)

            assertIs<RefreshedReleaseResult.Judged>(result)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertTrue(row.isUpdateAvailable)
            assertEquals("2.0.0", row.latestVersion)
            assertEquals("2.0.0", row.latestVersionName)
            assertEquals(200L, row.latestReleaseId)
            assertEquals(77L, row.latestAssetId)
            assertEquals("app-universal.apk", row.latestAssetName)
            assertEquals("https://example.test/2.0.0/app-universal.apk", row.latestAssetUrl)
            assertEquals(OCT_1, row.latestReleasePublishedAt)
            assertEquals("notes for 2.0.0", row.releaseNotes)
            assertEquals(1L, db.updateFenceDao.revisionOf(PKG))
            assertTrue(row.lastCheckedAt > 0L)
        }

    @Test
    fun a_refreshed_release_is_not_written_while_the_check_is_disabled() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(testApp().copy(updateCheckEnabled = false))
            val release = testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1)

            val result = repo.recordRefreshedRelease(PKG, release, release.assets.single())

            assertIs<RefreshedReleaseResult.NotTracked>(result)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertNull(row.latestVersion)
            assertFalse(row.isUpdateAvailable)
            assertEquals(0L, db.updateFenceDao.revisionOf(PKG))
            assertEquals(0L, row.lastCheckedAt)
        }

    @Test
    fun a_forced_refresh_never_reads_or_hashes_the_installed_file() {
        val monitor = FakePackageMonitor(onLookup = { error("no device lookup") })
        val verifier = FakeDigestVerifier(digest = "sha256:0967115f2813a3541eaef77de9d9d5773f1c0c04314b0bbfe4ff3b3b1c55b5d5")
        withRepo(packageMonitor = monitor, digestVerifier = verifier) { repo, db ->
            db.installedAppDao.insertApp(
                testApp(installed = "2.0.0", installedCode = 200L).copy(
                    installedAssetId = 999L,
                    installedAssetDigest = "sha256:0967115f2813a3541eaef77de9d9d5773f1c0c04314b0bbfe4ff3b3b1c55b5d5",
                    installedReleasePublishedAt = "2026-09-01T00:00:00Z",
                    latestVersion = "1.5.0",
                    latestReleaseId = 150L,
                    isUpdateAvailable = true,
                ),
            )
            val release =
                testRelease(
                    id = 200L,
                    tag = "2.0.0",
                    publishedAt = OCT_1,
                    assets =
                        listOf(
                            testAsset(
                                id = 2000L,
                                tag = "2.0.0",
                                digest = "sha256:0967115f2813a3541eaef77de9d9d5773f1c0c04314b0bbfe4ff3b3b1c55b5d5",
                            ),
                        ),
                )

            val result = repo.recordRefreshedRelease(PKG, release, release.assets.single())

            val outcome = assertIs<RefreshedReleaseResult.Judged>(result).outcome
            assertEquals(UpdateAvailability.UpToDate, outcome.availability)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertFalse(row.isUpdateAvailable)
            assertEquals(200L, row.latestReleaseId)
            assertEquals(1L, db.updateFenceDao.revisionOf(PKG))
        }
    }

    @Test
    fun recording_a_refreshed_release_for_a_pending_row_never_reads_the_device_or_hashes() {
        val monitor = FakePackageMonitor(onLookup = { error("no device lookup") })
        val verifier = FakeDigestVerifier(digest = "sha256:0967115f2813a3541eaef77de9d9d5773f1c0c04314b0bbfe4ff3b3b1c55b5d5")
        withRepo(packageMonitor = monitor, digestVerifier = verifier) { repo, db ->
            db.installedAppDao.insertApp(
                testApp(installed = "1.0.0", installedCode = 100L).copy(
                    isPendingInstall = true,
                    pendingInstallFilePath = "/tmp/p.apk",
                ),
            )
            val release = testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1)

            val result = repo.recordRefreshedRelease(PKG, release, release.assets.single())

            assertIs<RefreshedReleaseResult.Judged>(result)
            assertTrue(monitor.lookups.isEmpty(), "the pending row must not reach the device")
            assertTrue(verifier.computed.isEmpty(), "the pending row must not hash a file")
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertTrue(row.isUpdateAvailable)
            assertEquals(200L, row.latestReleaseId)
        }
    }

    @Test
    fun an_older_generic_window_does_not_regress_the_stored_release() =
        withRepo { repo, db ->
            val storedPublishedAt = publishedAgo(1.hours)
            db.installedAppDao.insertApp(
                testApp(installed = "2.0.0", installedCode = 200L).copy(
                    latestVersion = "3.0.0",
                    latestVersionCode = 300L,
                    latestReleaseId = 300L,
                    latestReleasePublishedAt = storedPublishedAt,
                    isUpdateAvailable = true,
                ),
            )

            val updated =
                repo.checkForUpdatesWithReleases(
                    PKG,
                    listOf(testRelease(id = 200L, tag = "2.5.0", publishedAt = OCT_1)),
                )

            assertTrue(updated, "the stored update still stands")
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertEquals("3.0.0", row.latestVersion)
            assertEquals(300L, row.latestReleaseId)
            assertEquals(storedPublishedAt, row.latestReleasePublishedAt)
            assertTrue(row.isUpdateAvailable)
            assertEquals(0L, db.updateFenceDao.revisionOf(PKG), "no write, no fence move")
        }

    @Test
    fun a_fed_window_drops_a_deleted_release_once_the_stored_one_is_a_day_old() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(
                testApp(installed = "2.0.0", installedCode = 200L).copy(
                    latestVersion = "3.0.0",
                    latestReleaseId = 300L,
                    latestReleasePublishedAt = publishedAgo(2.days),
                    isUpdateAvailable = true,
                ),
            )

            val updated =
                repo.checkForUpdatesWithReleases(
                    PKG,
                    listOf(testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1)),
                )

            assertFalse(updated)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertFalse(row.isUpdateAvailable)
            assertEquals("2.0.0", row.latestVersion)
        }

    @Test
    fun a_fed_window_that_lacks_a_fresh_stored_release_asks_github_and_trusts_the_answer() {
        val fetcher =
            FakeWindowFetcher { _, _ ->
                WindowFetchResult.Releases(listOf(testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1)))
            }
        withRepo(windowFetcher = fetcher) { repo, db ->
            db.installedAppDao.insertApp(
                testApp(installed = "2.0.0", installedCode = 200L).copy(
                    latestVersion = "3.0.0",
                    latestReleaseId = 300L,
                    latestReleasePublishedAt = publishedAgo(1.hours),
                    isUpdateAvailable = true,
                ),
            )

            val updated =
                repo.checkForUpdatesWithReleases(
                    PKG,
                    listOf(testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1)),
                )

            assertEquals(1, fetcher.calls.size)
            assertFalse(updated)
            assertFalse(assertNotNull(db.installedAppDao.getAppByPackage(PKG)).isUpdateAvailable)
        }
    }

    @Test
    fun a_check_uses_the_revision_it_read_before_the_evidence_work() {
        val verifier = FakeDigestVerifier(digest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437")
        val monitor = FakePackageMonitor(info = testPackageInfo(versionName = "nightly", versionCode = 23L))
        withRepo(packageMonitor = monitor, digestVerifier = verifier) { repo, db ->
            // A rolling tag reads as a pre-release, so the fed window has to keep those.
            db.installedAppDao.insertApp(
                testApp(installed = "nightly", installedCode = 23L).copy(includePreReleases = true),
            )
            val window = nightlyWindow()
            val winnerPublishedAt = publishedAgo(1.hours)

            // The first hash lands a newer winner before this check commits. Reading the revision
            // after the evidence would let the check overwrite it.
            verifier.onCompute = {
                repo.updateApp(
                    db.installedAppDao.getAppByPackage(PKG)!!.toDomain().copy(
                        latestVersion = "nightly",
                        latestReleaseId = 900L,
                        latestReleasePublishedAt = winnerPublishedAt,
                        isUpdateAvailable = true,
                    ),
                )
                verifier.onCompute = null
            }

            val outcome = repo.checkForUpdatesWithReleasesResult(PKG, window)

            assertTrue(outcome.isUpdateAvailable, "the newer winner decides")
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertEquals(900L, row.latestReleaseId)
            assertEquals(winnerPublishedAt, row.latestReleasePublishedAt)
            assertEquals(1L, db.updateFenceDao.revisionOf(PKG), "only the winner advanced the fence")
            // The retry reads the winner's row and stops at its stored release, so it never hashes
            // again: the stale selection is not reused.
            assertEquals(1, verifier.computed.size)
        }
    }

    @Test
    fun a_check_that_keeps_losing_reports_the_stored_outcome_instead_of_writing() {
        val verifier = FakeDigestVerifier(digest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437")
        val monitor = FakePackageMonitor(info = testPackageInfo(versionName = "nightly", versionCode = 23L))
        withRepo(packageMonitor = monitor, digestVerifier = verifier) { repo, db ->
            // A rolling tag reads as a pre-release, so the fed window has to keep those.
            db.installedAppDao.insertApp(
                testApp(installed = "nightly", installedCode = 23L).copy(includePreReleases = true),
            )

            // Every hash bumps the fence, so both attempts lose and nothing may be written.
            verifier.onCompute = { repo.setSkippedReleaseTag(PKG, null) }

            val outcome = repo.checkForUpdatesWithReleasesResult(PKG, nightlyWindow())

            assertEquals(UpdateAvailability.UpToDate, outcome.availability)
            assertEquals(UpdateReason.UP_TO_DATE, outcome.reason)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertNull(row.latestVersion)
            assertFalse(row.isUpdateAvailable)
            assertEquals(2L, db.updateFenceDao.revisionOf(PKG), "both attempts lost the fence")
        }
    }

    @Test
    fun disabling_checks_during_a_check_prevents_retry_from_restoring_the_update_flag() {
        val verifier = FakeDigestVerifier(digest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437")
        val monitor = FakePackageMonitor(info = testPackageInfo(versionName = "nightly", versionCode = 23L))
        withRepo(packageMonitor = monitor, digestVerifier = verifier) { repo, db ->
            // A rolling tag reads as a pre-release, so the fed window has to keep those.
            db.installedAppDao.insertApp(
                testApp(installed = "nightly", installedCode = 23L).copy(includePreReleases = true),
            )

            // The user switches checks off while the check is hashing: the fence moves and the
            // stored state is cleared, so the commit loses and the retry must respect that.
            verifier.onCompute = {
                repo.setUpdateCheckEnabled(PKG, false)
                verifier.onCompute = null
            }

            val outcome = repo.checkForUpdatesWithReleasesResult(PKG, nightlyWindow())

            assertEquals(UpdateAvailability.UpToDate, outcome.availability)
            assertEquals(UpdateReason.UP_TO_DATE, outcome.reason)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertFalse(row.updateCheckEnabled)
            assertFalse(row.isUpdateAvailable)
            assertNull(row.latestVersion)
            assertEquals(1L, db.updateFenceDao.revisionOf(PKG), "only the disable moved the fence")
            assertEquals(1, verifier.computed.size, "the retry never hashes again")
        }
    }

    @Test
    fun turning_off_prereleases_during_a_check_filters_tag_based_prereleases_on_retry() {
        val logger = FenceAdvancingLogger()
        withRepo(logger = logger) { repo, db ->
            // The user opted into pre-releases, so the fed window keeps the beta build.
            db.installedAppDao.insertApp(
                testApp(installed = "1.0.0", installedCode = 100L).copy(includePreReleases = true),
            )
            // Only the tag marks this build as a pre-release: the API flag is false.
            val beta = testRelease(id = 200L, tag = "2.0.0-beta1", publishedAt = OCT_1, isPrerelease = false)

            // The user switches pre-releases off while the check is in flight: the switch moves
            // the fence and the retry re-filters the window with the fresh row.
            logger.onUpdateCheck = {
                runBlocking { repo.setIncludePreReleases(PKG, false) }
            }

            val outcome = repo.checkForUpdatesWithReleasesResult(PKG, listOf(beta))

            assertEquals(UpdateAvailability.UpToDate, outcome.availability)
            assertEquals(UpdateReason.UP_TO_DATE, outcome.reason)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertFalse(row.includePreReleases)
            assertFalse(row.isUpdateAvailable)
            assertNull(row.latestVersion, "the retry must not write the filtered beta release")
            assertEquals(1L, db.updateFenceDao.revisionOf(PKG), "only the switch moved the fence")
        }
    }

    @Test
    fun an_install_event_advances_the_fence_inside_its_transaction() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(testApp())
            assertEquals(0L, db.updateFenceDao.revisionOf(PKG))

            repo.executeInTransaction {
                repo.updateInstalledVersion(
                    packageName = PKG,
                    installedVersion = "1.0.1",
                    installedVersionName = "1.0.1",
                    installedVersionCode = 101L,
                    isUpdateAvailable = false,
                )
            }

            assertEquals(1L, db.updateFenceDao.revisionOf(PKG))
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertEquals("1.0.1", row.installedVersion)
            assertEquals(101L, row.installedVersionCode)
        }

    @Test
    fun every_update_state_write_advances_the_fence() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(testApp())

            repo.updateAppVersion(
                packageName = PKG,
                newTag = "2.0.0",
                newReleaseId = 200L,
                newAssetId = 2000L,
                newAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                newReleasePublishedAt = OCT_1,
                newAssetName = "app.apk",
                newAssetUrl = "https://example.test/2.0.0/app.apk",
                newVersionName = "2.0.0",
                newVersionCode = 200L,
                signingFingerprint = null,
                isPendingInstall = false,
            )
            assertEquals(1L, db.updateFenceDao.revisionOf(PKG))
            assertEquals("2.0.0", db.installedAppDao.getAppByPackage(PKG)!!.installedVersion)

            repo.updateApp(
                db.installedAppDao
                    .getAppByPackage(PKG)!!
                    .toDomain()
                    .copy(isUpdateAvailable = true),
            )
            assertEquals(2L, db.updateFenceDao.revisionOf(PKG))

            repo.updateInstalledVersion(
                packageName = PKG,
                installedVersion = "2.1.0",
                installedVersionName = "2.1.0",
                installedVersionCode = 210L,
                isUpdateAvailable = false,
            )
            assertEquals(3L, db.updateFenceDao.revisionOf(PKG))

            repo.setSkippedReleaseTag(PKG, "3.0.0")
            assertEquals(4L, db.updateFenceDao.revisionOf(PKG))

            repo.clearInstallBinding(PKG)
            assertEquals(5L, db.updateFenceDao.revisionOf(PKG))

            repo.deleteInstalledApp(PKG)
            assertNull(db.installedAppDao.getAppByPackage(PKG))
            assertEquals(0L, db.updateFenceDao.revisionOf(PKG))
        }

    @Test
    fun deleting_an_app_removes_its_fence() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(testApp())
            db.updateFenceDao.advance(PKG, expectedRevision = 0)

            repo.deleteInstalledApp(PKG)

            assertNull(db.installedAppDao.getAppByPackage(PKG))
            assertEquals(0L, db.updateFenceDao.revisionOf(PKG))
        }

    private fun nightlyWindow() =
        listOf(
            testRelease(
                id = 200L,
                tag = "nightly",
                publishedAt = OCT_26,
                assets =
                    listOf(
                        testAsset(
                            id = 2000L,
                            tag = "nightly",
                            digest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                        ),
                    ),
            ),
            testRelease(
                id = 100L,
                tag = "nightly",
                publishedAt = OCT_24,
                assets =
                    listOf(
                        testAsset(
                            id = 1000L,
                            tag = "nightly",
                            digest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                        ),
                    ),
            ),
        )

    // A window from a lagging backend copy matches the installed release again while a
    // newer latest is already stored. The stored update must survive the check untouched.
    @Test
    fun a_lagging_window_does_not_move_the_stored_latest_backwards() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(
                testApp(packageName = PKG, installed = "2.11.0", installedCode = 211L)
                    .copy(
                        latestVersion = "2.12.0",
                        latestAssetUrl = "https://example.test/2.12.0/app.apk",
                        latestReleaseId = 212L,
                        latestReleasePublishedAt = publishedAgo(10.minutes),
                        isUpdateAvailable = true,
                        lastCheckedAt = 7L,
                    ),
            )

            val updated =
                repo.checkForUpdatesWithReleases(
                    PKG,
                    listOf(testRelease(id = 211L, tag = "2.11.0", publishedAt = publishedAgo(20.days))),
                )

            assertTrue(updated)
            val row = db.installedAppDao.getAppByPackage(PKG)!!
            assertTrue(row.isUpdateAvailable)
            assertEquals("2.12.0", row.latestVersion)
            assertEquals("https://example.test/2.12.0/app.apk", row.latestAssetUrl)
            assertEquals(212L, row.latestReleaseId)
            assertEquals(7L, row.lastCheckedAt)
        }

    // The list still holds the stored release, so an older match comes from the filter, not from
    // a lagging copy.
    @Test
    fun a_filter_that_matches_an_older_release_moves_the_stored_latest_back() =
        withRepo { repo, db ->
            val full =
                testRelease(
                    id = 212L,
                    tag = "2.12.0",
                    publishedAt = publishedAgo(1.hours),
                    assets = listOf(testAsset(id = 2120L, tag = "2.12.0", name = "app-full.apk")),
                )
            val lite =
                testRelease(
                    id = 211L,
                    tag = "2.11.0",
                    publishedAt = publishedAgo(5.hours),
                    assets = listOf(testAsset(id = 2110L, tag = "2.11.0", name = "app-lite.apk")),
                )
            db.installedAppDao.insertApp(
                testApp(packageName = PKG, installed = "2.10.0", installedCode = 210L)
                    .withStoredLatest(full)
                    .copy(assetFilterRegex = "lite", fallbackToOlderReleases = true),
            )

            val updated = repo.checkForUpdatesWithReleases(PKG, listOf(full, lite))

            assertTrue(updated)
            val row = db.installedAppDao.getAppByPackage(PKG)!!
            assertEquals("2.11.0", row.latestVersion)
            assertEquals(211L, row.latestReleaseId)
            assertEquals("app-lite.apk", row.latestAssetName)
            assertEquals("https://example.test/2.11.0/app-lite.apk", row.latestAssetUrl)
        }

    @Test
    fun turning_pre_releases_off_moves_the_stored_beta_back_to_the_stable_release() =
        withRepo { repo, db ->
            val beta = testRelease(id = 212L, tag = "2.12.0-beta1", publishedAt = publishedAgo(1.hours), isPrerelease = true)
            val stable = testRelease(id = 211L, tag = "2.11.0", publishedAt = publishedAgo(5.hours))
            db.installedAppDao.insertApp(
                testApp(packageName = PKG, installed = "2.10.0", installedCode = 210L)
                    .withStoredLatest(beta)
                    .copy(includePreReleases = false),
            )

            val updated = repo.checkForUpdatesWithReleases(PKG, listOf(beta, stable))

            assertTrue(updated)
            val row = db.installedAppDao.getAppByPackage(PKG)!!
            assertEquals("2.11.0", row.latestVersion)
            assertEquals(211L, row.latestReleaseId)
            assertEquals("https://example.test/2.11.0/app.apk", row.latestAssetUrl)
        }

    @Test
    fun turning_pre_releases_off_takes_the_offered_beta_back_when_there_is_no_stable_release() =
        withRepo { repo, db ->
            val beta = testRelease(id = 212L, tag = "2.12.0-beta1", publishedAt = publishedAgo(1.hours), isPrerelease = true)
            db.installedAppDao.insertApp(
                testApp(packageName = PKG, installed = "2.10.0", installedCode = 210L)
                    .withStoredLatest(beta)
                    .copy(includePreReleases = false),
            )

            assertFalse(repo.checkForUpdatesWithReleases(PKG, listOf(beta)))

            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertFalse(row.isUpdateAvailable)
            assertTrue(row.lastCheckedAt > 0L)
        }

    @Test
    fun a_deleted_release_is_taken_back_when_the_list_reaches_past_it() =
        withRepo { repo, db ->
            fun notes(id: Long) = listOf(testAsset(id = id, name = "release-notes.txt"))

            val deleted = testRelease(id = 300L, tag = "3.0.0", publishedAt = OCT_24)
            val newer = testRelease(id = 400L, tag = "notes-4", publishedAt = OCT_26, assets = notes(4000L))
            val older = testRelease(id = 200L, tag = "notes-2", publishedAt = OCT_1, assets = notes(2000L))
            db.installedAppDao.insertApp(testApp(installed = "2.0.0", installedCode = 200L).withStoredLatest(deleted))

            assertTrue(repo.checkForUpdatesWithReleases(PKG, listOf(newer)), "the list may just be too short")
            assertFalse(repo.checkForUpdatesWithReleases(PKG, listOf(newer, older)))

            assertFalse(assertNotNull(db.installedAppDao.getAppByPackage(PKG)).isUpdateAvailable)
        }

    private fun publishedAgo(age: Duration): String = (Clock.System.now() - age).toString()

    private fun InstalledAppEntity.withStoredLatest(release: GithubRelease): InstalledAppEntity {
        val asset = release.assets.single()
        return copy(
            latestVersion = release.tagName,
            latestAssetName = asset.name,
            latestAssetUrl = asset.downloadUrl,
            latestAssetSize = asset.size,
            latestReleaseId = release.id,
            latestAssetId = asset.id,
            latestReleasePublishedAt = release.publishedAt,
            isUpdateAvailable = true,
        )
    }

    private fun withRepo(
        packageMonitor: FakePackageMonitor = FakePackageMonitor(),
        digestVerifier: DigestVerifier = FakeDigestVerifier(),
        logger: KomiStoreLogger = NoopLogger,
        windowFetcher: UpdateWindowFetcher? = null,
        block: suspend (InstalledAppsRepositoryImpl, AppDatabase) -> Unit,
    ) = runBlocking {
        val db = inMemoryDatabase()
        try {
            block(
                testRepository(
                    db = db,
                    packageMonitor = packageMonitor,
                    digestVerifier = digestVerifier,
                    logger = logger,
                    windowFetcher = windowFetcher,
                ),
                db,
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun the_typed_outcome_can_be_read_back() =
        withRepo { repo, db ->
            val outcome =
                UpdateCheckResult(
                    availability = UpdateAvailability.UpToDate,
                    reason = UpdateReason.UP_TO_DATE,
                )
            val app = testApp().copy(updateCheckMetadataJson = UpdateCheckMetadataCodec.encode(outcome))
            db.installedAppDao.insertApp(app)

            assertEquals(outcome, repo.getUpdateCheckResult(app.packageName))
        }

    private companion object {
        const val PKG = "com.example.app"
        const val OCT_1 = "2026-10-01T00:00:00Z"
        const val OCT_24 = "2026-10-24T00:00:00Z"
        const val OCT_26 = "2026-10-26T00:00:00Z"
    }

    // The check logs its judgement right before it commits, so a hook here moves the fence in the
    // middle of a check without touching the store the check is about to write through.
    private class FenceAdvancingLogger : KomiStoreLogger {
        var onUpdateCheck: (() -> Unit)? = null

        override fun debug(message: String) {
            if (!message.startsWith("[UPDATE-CHECK]")) return
            val hook = onUpdateCheck ?: return
            onUpdateCheck = null
            hook()
        }

        override fun info(message: String) = Unit

        override fun warn(
            message: String,
            throwable: Throwable?,
        ) = Unit

        override fun error(
            message: String,
            throwable: Throwable?,
        ) = Unit
    }
}
