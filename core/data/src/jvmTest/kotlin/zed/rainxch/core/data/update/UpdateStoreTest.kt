package zed.rainxch.core.data.update

import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.inMemoryDatabase
import zed.rainxch.core.data.repository.FakeDigestVerifier
import zed.rainxch.core.data.repository.FakePackageMonitor
import zed.rainxch.core.data.repository.NoopLogger
import zed.rainxch.core.data.repository.testApp
import zed.rainxch.core.data.repository.testAsset
import zed.rainxch.core.data.repository.testPackageInfo
import zed.rainxch.core.data.repository.testRelease
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import zed.rainxch.core.domain.update.IngressGate
import zed.rainxch.core.domain.update.RawWindowInput
import zed.rainxch.core.domain.update.SourceContractProfile
import zed.rainxch.core.domain.update.UpdateAdvisory
import zed.rainxch.core.domain.update.toRawReleaseEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateStoreTest {
    @Test
    fun a_snapshot_reads_the_row_siblings_and_revision_together() =
        withStore { store, db ->
            val app = testApp()
            val sibling = testApp(packageName = "com.example.sibling")
            db.installedAppDao.insertApp(app)
            db.installedAppDao.insertApp(sibling)
            db.updateFenceDao.advance(app.packageName, expectedRevision = 0)

            val snapshot = assertNotNull(store.snapshot(app.packageName))

            assertEquals(app.packageName, snapshot.app.packageName)
            assertEquals(1L, snapshot.revision)
            assertEquals(setOf(app.packageName, sibling.packageName), snapshot.repoSiblings.map { it.packageName }.toSet())
        }

    @Test
    fun a_second_write_with_the_same_revision_is_rejected() =
        withStore { store, db ->
            val app = testApp()
            db.installedAppDao.insertApp(app)
            val match = releaseMatch()
            val outcome = updateAvailableResult()
            val write =
                UpdateWrite.Known(
                    latestMatch = match,
                    isUpdateAvailable = true,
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
                        latestMatch = releaseMatch(),
                        isUpdateAvailable = true,
                        outcome = updateAvailableResult(),
                        skipBecameStale = true,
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
            val stale = UpdateSnapshot(app = app, revision = 0)

            assertFalse(store.commit(stale, UpdateWrite.Unmatched(), VariantReport.Keep))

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
                        latestMatch = releaseMatch(),
                        isUpdateAvailable = true,
                        outcome = updateAvailableResult(),
                    ),
                    VariantReport.Observed(wasLost = false),
                ),
            )

            assertNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertNull(db.updateFenceDao.storedRevision(app.packageName))
        }

    @Test
    fun committing_a_claimed_install_rebinds_group2_separately_from_group3_latest_match() =
        withStore { store, db ->
            val app =
                testApp().copy(
                    installedReleaseId = 150L,
                    installedAssetId = 1500L,
                    installedAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                    installedReleasePublishedAt = "2026-09-01T00:00:00Z",
                )
            db.installedAppDao.insertApp(app)
            val olderClaimed = provenReleaseMatch(id = 180L, assetId = 1800L, tag = "1.8.0", publishedAt = "2026-09-15T00:00:00Z")
            val newerLatest = releaseMatch()
            val write =
                UpdateWrite.Known(
                    latestMatch = newerLatest,
                    isUpdateAvailable = true,
                    outcome = updateAvailableResult(),
                    claimedInstall =
                        ClaimedInstallWrite(
                            release = olderClaimed.release,
                            asset = olderClaimed.asset,
                            digest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                            boundAt = 5_000L,
                            claimedVariant = ClaimedVariantPin("foss", "foss", null, 0, 2),
                        ),
                )
            val snapshot = assertNotNull(store.snapshot(app.packageName))

            assertTrue(store.commit(snapshot, write, VariantReport.Observed(wasLost = false)))

            val rebound = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertEquals("1.8.0", rebound.installedVersion)
            assertEquals(180L, rebound.installedReleaseId)
            assertEquals(1800L, rebound.installedAssetId)
            assertEquals("sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4", rebound.installedAssetDigest)
            assertEquals("2026-09-15T00:00:00Z", rebound.installedReleasePublishedAt)
            assertEquals(5_000L, rebound.boundAt)
            assertEquals("foss", rebound.preferredAssetVariant)
            assertEquals("2.0.0", rebound.latestVersion)
            assertEquals(200L, rebound.latestReleaseId)
            assertTrue(rebound.isUpdateAvailable)
            assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))
        }

    @Test
    fun disabling_update_checks_rejects_an_in_flight_commit() =
        withStore { store, db ->
            val app = testApp()
            db.installedAppDao.insertApp(app)
            val snapshot = assertNotNull(store.snapshot(app.packageName))

            db.installedAppDao.updateUpdateCheckEnabled(app.packageName, false)

            assertFalse(
                store.commit(
                    snapshot,
                    UpdateWrite.Known(
                        latestMatch = releaseMatch(),
                        isUpdateAvailable = true,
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
    fun policy_change_keeps_the_known_update_until_the_next_check() =
        withStore { store, db ->
            val initialCheckedAt = 123_456L
            val app =
                testApp().copy(
                    includePreReleases = true,
                    isUpdateAvailable = true,
                    latestVersion = "2.0.0-beta1",
                    latestReleasePublishedAt = "2026-10-01T00:00:00Z",
                    lastCheckedAt = initialCheckedAt,
                    updateCheckMetadataJson = UpdateCheckMetadataCodec.encode(updateAvailableResult()),
                )
            db.installedAppDao.insertApp(app)

            assertTrue(store.setIncludePreReleases(app.packageName, false))

            val row = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertFalse(row.includePreReleases)
            assertTrue(row.isUpdateAvailable)
            assertEquals(app.latestVersion, row.latestVersion)
            assertEquals(app.latestReleasePublishedAt, row.latestReleasePublishedAt)
            assertEquals(app.updateCheckMetadataJson, row.updateCheckMetadataJson)
            assertEquals(0L, row.lastCheckedAt)
            assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))
        }

    @Test
    fun a_changed_setting_stays_unchecked_until_a_check_answers_for_the_offered_update() =
        withStore { store, db ->
            val app = testApp().copy(isUpdateAvailable = true, latestVersion = "2.0.0", lastCheckedAt = 123_456L)
            db.installedAppDao.insertApp(app)
            val noAnswer = UpdateCheckResult(UpdateAvailability.Unknown(emptyList()), UpdateReason.INSUFFICIENT_EVIDENCE)

            suspend fun checkedAt() = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName)).lastCheckedAt

            assertTrue(store.setAssetFilter(app.packageName, ".*arm64.*", false))
            store.markChecked(app.packageName)
            assertEquals(0L, checkedAt())
            assertTrue(
                store.commit(
                    assertNotNull(store.snapshot(app.packageName)),
                    UpdateWrite.Unverified(noAnswer),
                    VariantReport.Keep,
                ),
            )
            assertEquals(0L, checkedAt())

            assertTrue(
                store.commit(
                    assertNotNull(store.snapshot(app.packageName)),
                    UpdateWrite.Known(releaseMatch(), isUpdateAvailable = true, outcome = updateAvailableResult()),
                    VariantReport.Keep,
                ),
            )
            assertTrue(checkedAt() > 0L)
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
                        latestMatch = releaseMatch(),
                        isUpdateAvailable = true,
                        outcome = updateAvailableResult(),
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
                        latestMatch = releaseMatch(),
                        isUpdateAvailable = true,
                        outcome = updateAvailableResult(),
                    ),
                    VariantReport.Observed(wasLost = false),
                ),
            )

            assertFalse(db.installedAppDao.getAppByPackage(app.packageName)!!.preferredVariantStale)
        }

    @Test
    fun an_update_state_write_advances_the_fence_and_clears_stale_metadata() =
        withStore { store, db ->
            val app =
                testApp().copy(
                    updateCheckMetadataJson =
                        UpdateCheckMetadataCodec.encode(
                            UpdateCheckResult(
                                availability = UpdateAvailability.UpToDate,
                                reason = UpdateReason.UP_TO_DATE,
                                advisory = UpdateAdvisory.LOCAL_AHEAD_OF_REMOTE,
                            ),
                        ),
                )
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

            val updated = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))
            assertEquals("1.0.1", updated.installedVersion)
            assertNull(updated.updateCheckMetadataJson)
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

    @Test
    fun rolling_slot_skip_persists_asset_effective_time_and_never_self_erases_on_recheck() =
        withStore { store, db ->
            val app = boundRollingCiEntity(DIGEST_OLD)
            db.installedAppDao.insertApp(app)
            val gateway = testGateway(store)
            val batch1 = admitSingleCiRelease("ci-1", 5001L, DIGEST_CURRENT, "2026-03-10T12:00:00Z")

            val firstOutcome = gateway.check(assertNotNull(store.snapshot(app.packageName)), batch1, true, "op-ci-1")
            assertEquals(UpdateAvailability.UpdateAvailable, firstOutcome.availability)
            assertEquals(
                "2026-03-10T12:00:00Z",
                assertNotNull(db.installedAppDao.getAppByPackage(app.packageName)).latestReleasePublishedAt,
            )

            store.setSkippedReleaseTag(app.packageName, "ci")
            val afterSkip = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertFalse(afterSkip.isUpdateAvailable)
            assertEquals("ci", afterSkip.skippedReleaseTag)

            val recheckOutcome = gateway.check(assertNotNull(store.snapshot(app.packageName)), batch1, true, "op-ci-2")
            assertEquals(UpdateAvailability.UpToDate, recheckOutcome.availability)
            val afterRecheck = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertFalse(afterRecheck.isUpdateAvailable)
            assertEquals("ci", afterRecheck.skippedReleaseTag)

            val batch2 = admitSingleCiRelease("ci-2", 5002L, DIGEST_NEXT, "2026-03-15T12:00:00Z")
            val supersededOutcome = gateway.check(assertNotNull(store.snapshot(app.packageName)), batch2, true, "op-ci-3")
            assertEquals(UpdateAvailability.UpdateAvailable, supersededOutcome.availability)
            val afterSupersede = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertTrue(afterSupersede.isUpdateAvailable)
            assertNull(afterSupersede.skippedReleaseTag)
        }

    @Test
    fun probe_claiming_unversioned_multi_apk_asset_updates_installed_asset_name_and_renarrows_cleanly() =
        withStore { store, db ->
            val unboundExternal =
                testApp().copy(
                    installedVersion = "CI",
                    installedAssetName = null,
                    installedReleaseId = null,
                    installedAssetId = null,
                    installedAssetDigest = null,
                    installedReleasePublishedAt = null,
                    boundAt = null,
                    includePreReleases = true,
                )
            db.installedAppDao.insertApp(unboundExternal)
            val gateway = testGateway(store, localSourceDir = "/data/app/ehviewer/base.apk", verifiedDigest = DIGEST_CURRENT)
            val multiApkCi =
                testRelease(
                    id = 600L,
                    tag = "CI",
                    publishedAt = "2024-01-01T00:00:00Z",
                    isPrerelease = true,
                    assets =
                        listOf(
                            testAsset(id = 6001L, tag = "CI", name = "EhViewer-gms.apk", digest = DIGEST_OLD)
                                .copy(updatedAt = "2026-03-10T12:00:00Z"),
                            testAsset(id = 6002L, tag = "CI", name = "EhViewer-oss.apk", digest = DIGEST_CURRENT)
                                .copy(updatedAt = "2026-03-10T12:00:00Z"),
                        ),
                )
            val batch =
                assertNotNull(
                    IngressGate.admit(
                        RawWindowInput("ci-claim", 1L, SourceContractProfile.githubDirect(), listOf(multiApkCi.toRawReleaseEntry())),
                    ),
                )

            val outcome = gateway.check(assertNotNull(store.snapshot(unboundExternal.packageName)), batch, true, "op-claim")
            assertEquals(UpdateAvailability.UpToDate, outcome.availability)
            val updatedRow = assertNotNull(db.installedAppDao.getAppByPackage(unboundExternal.packageName))
            assertFalse(updatedRow.isUpdateAvailable)
            assertEquals("EhViewer-oss.apk", updatedRow.installedAssetName)
            assertEquals(6002L, updatedRow.installedAssetId)
            assertEquals(DIGEST_CURRENT, updatedRow.installedAssetDigest)
        }

    @Test
    fun skipping_older_tag_does_not_clear_concurrently_committed_newer_update() =
        withStore { store, db ->
            val metadata = UpdateCheckMetadataCodec.encode(updateAvailableResult())
            val app =
                testApp().copy(
                    latestVersion = "3.0.0",
                    isUpdateAvailable = true,
                    updateCheckMetadataJson = metadata,
                )
            db.installedAppDao.insertApp(app)

            store.setSkippedReleaseTag(app.packageName, "2.0.0")

            val afterStaleSkip = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertEquals("2.0.0", afterStaleSkip.skippedReleaseTag)
            assertTrue(afterStaleSkip.isUpdateAvailable)
            assertEquals(metadata, afterStaleSkip.updateCheckMetadataJson)
            assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))

            store.setSkippedReleaseTag(app.packageName, "3.0.0")

            val afterMatchingSkip = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
            assertEquals("3.0.0", afterMatchingSkip.skippedReleaseTag)
            assertFalse(afterMatchingSkip.isUpdateAvailable)
            assertNull(afterMatchingSkip.updateCheckMetadataJson)
            assertEquals(2L, db.updateFenceDao.revisionOf(app.packageName))
        }

    private fun boundRollingCiEntity(installedDigest: String) =
        testApp().copy(
            installedVersion = "CI",
            installedReleaseId = 500L,
            installedAssetId = 5000L,
            installedAssetDigest = installedDigest,
            installedReleasePublishedAt = "2026-03-01T00:00:00Z",
            boundAt = 100L,
            includePreReleases = true,
            detectAssetRebuildsInRelease = true,
        )

    private fun testGateway(
        store: UpdateStore,
        localSourceDir: String? = null,
        verifiedDigest: String? = null,
    ): UpdateGateway {
        val pkgInfo =
            if (localSourceDir != null) {
                testPackageInfo(apkPath = localSourceDir)
            } else {
                testPackageInfo()
            }
        return UpdateGateway(
            LocalProbePort(FakePackageMonitor(pkgInfo), FakeDigestVerifier(verifiedDigest)),
            FirstApkInstaller,
            store,
            NoopLogger,
        )
    }

    private fun admitSingleCiRelease(
        batchId: String,
        assetId: Long,
        digest: String,
        updatedAt: String,
    ) = assertNotNull(
        IngressGate.admit(
            RawWindowInput(
                batchId = batchId,
                observedAtMonotonicMs = 1L,
                sourceProfile = SourceContractProfile.githubDirect(),
                rawReleases =
                    listOf(
                        testRelease(
                            id = 500L,
                            tag = "CI",
                            publishedAt = "2024-01-01T00:00:00Z",
                            isPrerelease = true,
                            assets =
                                listOf(
                                    testAsset(id = assetId, tag = "CI", name = "EhViewer-ci.apk", digest = digest)
                                        .copy(updatedAt = updatedAt),
                                ),
                        ).toRawReleaseEntry(),
                    ),
            ),
        ),
    )

    private companion object {
        const val DIGEST_OLD = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val DIGEST_CURRENT = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4"
        const val DIGEST_NEXT = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4"
    }

    private object FirstApkInstaller : Installer {
        override suspend fun isSupported(extOrMime: String): Boolean = true

        override suspend fun ensurePermissionsOrThrow(extOrMime: String) = Unit

        override suspend fun install(
            filePath: String,
            extOrMime: String,
            allowUserActionPrompt: Boolean,
        ): InstallOutcome = InstallOutcome.COMPLETED

        override fun uninstall(packageName: String) = Unit

        override fun isAssetInstallable(assetName: String): Boolean = assetName.endsWith(".apk", ignoreCase = true)

        override fun choosePrimaryAsset(assets: List<GithubAsset>): GithubAsset? = assets.firstOrNull()

        override fun detectSystemArchitecture(): SystemArchitecture = SystemArchitecture.AARCH64

        override fun isObtainiumInstalled(): Boolean = false

        override fun openInObtainium(
            repoUrl: String,
            onOpenInstaller: () -> Unit,
        ) = Unit

        override fun isAppManagerInstalled(): Boolean = false

        override fun openInAppManager(
            filePath: String,
            onOpenInstaller: () -> Unit,
        ) = Unit

        override fun getApkInfoExtractor(): InstallerInfoExtractor =
            object : InstallerInfoExtractor {
                override suspend fun extractPackageInfo(filePath: String) = null
            }

        override fun openApp(packageName: String): Boolean = false

        override fun openWithExternalInstaller(filePath: String) = Unit
    }

    private fun provenReleaseMatch(
        id: Long = 200L,
        assetId: Long = 2000L,
        tag: String = "2.0.0",
        publishedAt: String = "2026-10-01T00:00:00Z",
    ): ReleaseMatch {
        val release =
            testRelease(
                id = id,
                tag = tag,
                publishedAt = publishedAt,
                assets =
                    listOf(
                        testAsset(
                            id = assetId,
                            tag = tag,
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
