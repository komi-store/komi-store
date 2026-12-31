package zed.rainxch.core.domain.model.installation

import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.update.ArbiterDecision
import zed.rainxch.core.domain.update.AssetCandidate
import zed.rainxch.core.domain.update.InstallBindingState
import zed.rainxch.core.domain.update.NarrowedContext
import zed.rainxch.core.domain.update.ObservationBatch
import zed.rainxch.core.domain.update.ReleaseCandidate
import zed.rainxch.core.domain.update.SelectedAssetMatch
import zed.rainxch.core.domain.update.SourceContractProfile
import zed.rainxch.core.domain.update.UpdateArbiter
import zed.rainxch.core.domain.update.UpdateEvaluationInput
import zed.rainxch.core.domain.utils.VersionMath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InstalledAppUpdatesTest {
    @Test
    fun settling_a_park_the_device_already_runs_clears_the_pointer() {
        val parked =
            testInstalledApp(
                isPendingInstall = true,
                pendingInstallFilePath = "/tmp/app.apk",
            )

        val settled =
            parked
                .settlePendingFromSystem(versionName = "1.0.0", versionCode = 100L)
                .clearInstall()

        assertFalse(settled.isPendingInstall)
        assertEquals(null, settled.pendingInstallFilePath)
    }

    @Test
    fun a_confirmed_install_records_the_release_timestamp() {
        val result =
            app().confirmInstall(
                tag = "2.0.0",
                releaseId = 7L,
                assetId = 8L,
                assetDigest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                releasePublishedAt = "2026-10-01T00:00:00Z",
                assetName = "app-2.0.0.apk",
                assetUrl = "https://dl/app-2.0.0.apk",
                versionName = "2.0.0",
                versionCode = 200L,
                signingFingerprint = "SHA",
                at = 3_000L,
            )

        assertEquals("2026-10-01T00:00:00Z", result.installedReleasePublishedAt)
    }

    @Test
    fun mark_pending_records_the_installer_handoff_metadata() {
        val result =
            app().stageInstall(
                releaseId = 7L,
                assetId = 8L,
                assetDigest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                startedAt = 1_234L,
                pendingInstallVersionCode = 200L,
            )

        assertEquals(1_234L, result.pendingInstallStartedAt)
        assertEquals(200L, result.pendingInstallVersionCode)
    }

    @Test
    fun a_confirmed_install_binds_the_row_and_clears_the_park_start() {
        val parked =
            app().copy(
                isPendingInstall = true,
                pendingInstallStartedAt = 1_000L,
            )

        val result =
            parked.confirmInstall(
                tag = "2.0.0",
                assetName = "app-2.0.0.apk",
                assetUrl = "https://dl/app-2.0.0.apk",
                versionName = "2.0.0",
                versionCode = 200L,
                signingFingerprint = null,
                at = 5_000L,
            )

        assertNull(result.pendingInstallStartedAt)
        assertEquals(5_000L, result.boundAt)
    }

    @Test
    fun a_staged_install_does_not_bind_or_mutate_installed_baseline() {
        val baseline = app().copy(boundAt = 2_000L)
        val result =
            baseline.stageInstall(
                releaseId = 900L,
                assetId = 901L,
                assetDigest = "sha256:8d906d61f92c9696387e566ecee255b733c79536074173a8eab915bad2d1fa28",
                startedAt = 5_000L,
                pendingInstallVersionCode = 200L,
            )

        assertEquals(2_000L, result.boundAt)
        assertEquals("1.0.0", result.installedVersion)
        assertEquals(100L, result.installedVersionCode)
        assertTrue(result.isPendingInstall)
        assertEquals(5_000L, result.pendingInstallStartedAt)
        assertEquals(200L, result.pendingInstallVersionCode)
    }

    @Test
    fun a_system_settlement_binds_at_the_system_install_time() {
        val parked =
            app().copy(
                isPendingInstall = true,
                pendingInstallStartedAt = 1_000L,
            )

        val result =
            parked.settleInstallFromSystem(
                PendingInstallResolution.Reached(
                    resolvedTag = "2.0.0",
                    versionName = "2.0.0",
                    versionCode = 200L,
                    installedAt = 4_000L,
                ),
            )

        assertEquals(4_000L, result.boundAt)
        assertEquals(4_000L, result.lastUpdatedAt)
        assertNull(result.pendingInstallStartedAt)
    }

    @Test
    fun a_system_timestamp_after_the_park_proves_the_install() {
        val parked = app().copy(pendingInstallStartedAt = 1_000L)

        assertTrue(parked.isInstalledAfterPark(info(updatedAt = 1_000L)))
        assertFalse(parked.isInstalledAfterPark(info(updatedAt = 999L)))
        assertFalse(parked.isInstalledAfterPark(null))
    }

    @Test
    fun a_legacy_null_binding_is_not_invalidated_by_a_timestamp() {
        val legacy = app().copy(boundAt = null)

        assertFalse(legacy.isInstalledAfterBinding(info(updatedAt = Long.MAX_VALUE)))
    }

    private fun info(
        updatedAt: Long,
        versionName: String = "2.0.0",
        versionCode: Long = 200L,
    ): SystemPackageInfo =
        SystemPackageInfo(
            packageName = "test.app",
            versionName = versionName,
            versionCode = versionCode,
            isInstalled = true,
            signingFingerprint = null,
            lastUpdateTime = updatedAt,
        )

    @Test
    fun a_settled_identity_adopts_the_parked_release_timestamp() {
        val parked =
            app(latestVersionCode = 200L).copy(
                isPendingInstall = true,
                pendingInstallReleaseId = 7L,
                pendingInstallAssetId = 8L,
                pendingInstallAssetDigest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                pendingInstallReleasePublishedAt = "2026-10-01T00:00:00Z",
            )

        val settled = parked.withSettledInstallIdentity(versionCode = 200L)

        assertEquals("2026-10-01T00:00:00Z", settled.installedReleasePublishedAt)
        assertEquals(null, settled.pendingInstallReleasePublishedAt)
    }

    @Test
    fun settling_an_adopted_first_install_without_latest_snapshot_promotes_pending_provenance() {
        val adopted =
            testInstalledApp(
                installedVersion = "",
                installedVersionName = null,
                installedVersionCode = 0L,
                latestVersion = null,
                latestVersionName = null,
                latestVersionCode = null,
                isUpdateAvailable = false,
                isPendingInstall = true,
                pendingInstallVersion = "3.0.0",
                pendingInstallAssetName = "app-3.apk",
            ).copy(
                latestAssetUrl = null,
                pendingInstallVersionCode = 3041L,
                pendingInstallReleaseId = 99L,
                pendingInstallAssetId = 88L,
                pendingInstallAssetDigest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                pendingInstallStartedAt = 1_000L,
            )

        val stillRunningTheOldBuild =
            adopted.pendingInstallResolution(
                info(updatedAt = 2_000L, versionName = "1.0.0", versionCode = 100L),
            )
        assertEquals(PendingInstallResolution.Keep, stillRunningTheOldBuild)

        val reached =
            adopted.pendingInstallResolution(
                info(updatedAt = 2_000L, versionName = "3.0.0", versionCode = 3041L),
            )
        assertIs<PendingInstallResolution.Reached>(reached)

        val settled = adopted.settleInstallFromSystem(reached)

        assertEquals(99L, settled.installedReleaseId)
        assertEquals("sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", settled.installedAssetDigest)
        assertEquals("app-3.apk", settled.installedAssetName)
    }

    @Test
    fun proven_event_settlement_carries_parked_asset_name() {
        val parked =
            app(isPendingInstall = true).copy(
                pendingInstallReleaseId = 7L,
                pendingInstallAssetId = 8L,
                pendingInstallAssetDigest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                pendingInstallAssetName = "app-2.0.0.apk",
            )

        val settled =
            parked.settleInstallFromEvent(
                tag = "2.0.0",
                versionName = "2.0.0",
                versionCode = 200L,
                at = 3_000L,
            )

        assertEquals("app-2.0.0.apk", settled.installedAssetName)
        assertEquals("https://dl/app-2.0.0.apk", settled.installedAssetUrl)
    }

    private fun app(
        installedVersion: String = "1.0.0",
        installedVersionName: String? = "1.0.0",
        installedVersionCode: Long = 100L,
        latestVersion: String? = "2.0.0",
        latestVersionCode: Long? = 200L,
        latestVersionName: String? = "2.0.0",
        isUpdateAvailable: Boolean = true,
        isPendingInstall: Boolean = false,
        pendingFilePath: String? = "/data/parked.apk",
        skippedReleaseTag: String? = null,
    ): InstalledApp =
        testInstalledApp(
            installedVersion = installedVersion,
            installedVersionName = installedVersionName,
            installedVersionCode = installedVersionCode,
            latestVersion = latestVersion,
            latestVersionName = latestVersionName,
            latestVersionCode = latestVersionCode,
            isUpdateAvailable = isUpdateAvailable,
            isPendingInstall = isPendingInstall,
            pendingInstallFilePath = pendingFilePath,
            latestReleasePublishedAt = "2026-08-01T00:00:00Z",
            skippedReleaseTag = skippedReleaseTag,
        )

    private fun parkedRollingTagBuild(
        snapshotCode: Long? = null,
        snapshotReleaseId: Long? = 7_001L,
        snapshotAssetId: Long? = 7_002L,
        snapshotDigest: String? = "sha256:2a3b62b53ddb9f167b63d22202a360811ba78df015021f704d01ee9abad4169c",
        storedReleaseId: Long? = 7_001L,
        storedAssetId: Long? = 7_002L,
        storedDigest: String? = "sha256:2a3b62b53ddb9f167b63d22202a360811ba78df015021f704d01ee9abad4169c",
    ): InstalledApp =
        app(
            installedVersion = "testbuild-all-prs-20261025u",
            installedVersionCode = 23L,
            latestVersion = "testbuild-all-prs-20261201",
            latestVersionCode = snapshotCode,
            isUpdateAvailable = true,
            isPendingInstall = true,
        ).copy(
            installedVersionName = "1.9.4",
            installedReleaseId = storedReleaseId,
            installedAssetId = storedAssetId,
            installedAssetDigest = storedDigest,
            latestReleaseId = snapshotReleaseId,
            latestAssetId = snapshotAssetId,
            latestAssetDigest = snapshotDigest,
            pendingInstallVersion = "testbuild-all-prs-20261201",
            pendingInstallVersionCode = 23L,
            pendingInstallStartedAt = 1_000L,
            pendingInstallReleaseId = storedReleaseId,
            pendingInstallAssetId = storedAssetId,
            pendingInstallAssetDigest = storedDigest,
        )

    private fun settleRollingTagPark(parked: InstalledApp): InstalledApp {
        val reached =
            parked.pendingInstallResolution(
                info(updatedAt = 3_000L, versionName = "1.9.4", versionCode = 23L),
            )
        return parked.settleInstallFromSystem(
            assertIs<PendingInstallResolution.Reached>(reached),
        )
    }

    @Test
    fun a_matching_code_does_not_relabel_a_different_installed_build() {
        val app =
            app().copy(
                installedVersion = "1.0.0",
                installedVersionCode = 100L,
                installedAssetDigest = "sha256:a51a6c19a1ffc7416827e89adf20749d23ad42452c396cf7e627409f2896922c",
                latestVersion = "2.0.0",
                latestVersionCode = 200L,
                latestAssetDigest = "sha256:5e1e2bcac305958b27077ca136f35f0abae7cf38c9af678f7d220ed0cb51d4f8",
            )

        assertEquals("1.0.0", app.tagForObservedBuild("2.0.0", 200L))
    }

    @Test
    fun confirmInstallWritesInstallZone() {
        val result =
            app().confirmInstall(
                tag = "2.0.0",
                assetName = "app-2.0.0.apk",
                assetUrl = "https://dl/app-2.0.0.apk",
                versionName = "2.0.0",
                versionCode = 200L,
                signingFingerprint = "SHA-NEW",
                at = 9999L,
            )

        assertEquals("2.0.0", result.installedVersion)
        assertEquals("app-2.0.0.apk", result.installedAssetName)
        assertEquals("https://dl/app-2.0.0.apk", result.installedAssetUrl)
        assertEquals("2.0.0", result.installedVersionName)
        assertEquals(200L, result.installedVersionCode)
        assertEquals("SHA-NEW", result.signingFingerprint)
        assertEquals(9999L, result.lastUpdatedAt)
        assertEquals(9999L, result.lastCheckedAt)
        assertFalse(result.isPendingInstall)
    }

    @Test
    fun confirmInstallKeepsTheStoredSignerWhenNoneIsReported() {
        val result =
            app().confirmInstall(
                tag = "2.0.0",
                assetName = "a",
                assetUrl = "u",
                versionName = "2.0.0",
                versionCode = 200L,
                signingFingerprint = null,
                at = 1L,
            )

        assertEquals("SHA", result.signingFingerprint)
    }

    @Test
    fun confirmInstallClearsUpdateFlagWhenLatestMatchesInstalled() {
        val result =
            app().confirmInstall(
                tag = "2.0.0",
                assetName = "a",
                assetUrl = "u",
                versionName = "2.0.0",
                versionCode = 200L,
                signingFingerprint = null,
                at = 1L,
            )
        assertFalse(result.isUpdateAvailable)
        assertEquals(200L, result.latestVersionCode)
    }

    @Test
    fun confirmInstallKeepsUpdateFlagWhenSnapshotStillNewer() {
        val result =
            app(latestVersion = "3.0.0", latestVersionCode = 300L).confirmInstall(
                tag = "2.0.0",
                assetName = "a",
                assetUrl = "u",
                versionName = "2.0.0",
                versionCode = 200L,
                signingFingerprint = null,
                at = 1L,
            )
        assertTrue(result.isUpdateAvailable)
        assertEquals(300L, result.latestVersionCode)
    }

    @Test
    fun confirmInstallDoesNotCountAsACheckForAnOfferOfAnOldSetting() {
        val result =
            app(latestVersion = "3.0.0", latestVersionCode = 300L).copy(lastCheckedAt = 0L).confirmInstall(
                tag = "2.0.0",
                assetName = "a",
                assetUrl = "u",
                versionName = "2.0.0",
                versionCode = 200L,
                signingFingerprint = null,
                at = 1L,
            )
        assertTrue(result.isUpdateAvailable)
        assertTrue(result.isRecheckPending)
    }

    @Test
    fun confirmInstallDoesNotCountAsTheFirstCheck() {
        val result =
            app(latestVersion = null, latestVersionCode = null, isUpdateAvailable = false).copy(lastCheckedAt = 0L).confirmInstall(
                tag = "1.0.0",
                assetName = "a",
                assetUrl = "u",
                versionName = "1.0.0",
                versionCode = 100L,
                signingFingerprint = null,
                at = 1L,
            )
        assertTrue(result.isNeverChecked)
    }

    @Test
    fun confirmInstallKeepsASkippedLatestHiddenAfterARollback() {
        val result =
            app(
                installedVersion = "2.0.0",
                installedVersionCode = 200L,
                latestVersion = "2.0.0",
                latestVersionCode = 200L,
                skippedReleaseTag = "2.0.0",
            ).confirmInstall(
                tag = "1.9.0",
                assetName = "a",
                assetUrl = "u",
                versionName = "1.9.0",
                versionCode = 190L,
                signingFingerprint = null,
                at = 1L,
            )
        assertFalse(result.isUpdateAvailable)
        assertEquals(200L, result.latestVersionCode)
        assertEquals("2.0.0", result.skippedReleaseTag)
    }

    @Test
    fun confirmInstallKeepsFlagWhenLandedBuildIsOlderThanTarget() {
        val result =
            app(latestVersion = "2.0.0", latestVersionCode = 200L).confirmInstall(
                tag = "2.0.0",
                assetName = "a",
                assetUrl = "u",
                versionName = "1.5.0",
                versionCode = 150L,
                signingFingerprint = null,
                at = 1L,
            )
        assertTrue(result.isUpdateAvailable)
        assertEquals(200L, result.latestVersionCode)
    }

    @Test
    fun confirmInstallKeepsFlagWhenLandedCodeIsBelowTargetCode() {
        val result =
            app(latestVersion = "2.0.0", latestVersionCode = 200L).confirmInstall(
                tag = "2.0.0",
                assetName = "a",
                assetUrl = "u",
                versionName = "2.0.0",
                versionCode = 199L,
                signingFingerprint = null,
                at = 1L,
            )
        assertTrue(result.isUpdateAvailable)
        assertEquals(200L, result.latestVersionCode)
    }

    @Test
    fun confirmInstallReleasesTheTimestampLatchAndKeepsTheSnapshotCode() {
        val result =
            app(
                latestVersion = "nightly",
                latestVersionCode = 500L,
                isUpdateAvailable = true,
            ).confirmInstall(
                tag = "nightly",
                assetName = "a",
                assetUrl = "u",
                versionName = "26.09.01",
                versionCode = 500L,
                signingFingerprint = null,
                at = 1L,
            )
        assertFalse(result.isUpdateAvailable)
        assertEquals(500L, result.latestVersionCode)
        assertEquals("nightly", result.installedVersion)
    }

    @Test
    fun confirmInstallKeepsTheLatchWhenTheLandedBuildIsOlderThanTheSnapshot() {
        val result =
            app(
                latestVersion = "nightly",
                latestVersionCode = 500L,
                isUpdateAvailable = true,
            ).confirmInstall(
                tag = "nightly",
                assetName = "a",
                assetUrl = "u",
                versionName = "26.09.01",
                versionCode = 400L,
                signingFingerprint = null,
                at = 1L,
            )
        assertTrue(result.isUpdateAvailable)
        assertEquals(500L, result.latestVersionCode)
    }

    @Test
    fun a_rolling_tag_replaced_during_the_install_stays_offered_with_the_rebuild_switch_off() {
        val offered = { tag: String ->
            app(latestVersion = tag, latestVersionCode = null, isUpdateAvailable = true)
                .copy(
                    detectAssetRebuildsInRelease = false,
                    latestReleaseId = 100L,
                    latestAssetId = 102L,
                ).confirmInstall(
                    tag = tag,
                    releaseId = 100L,
                    assetId = 101L,
                    assetName = "a",
                    assetUrl = "u",
                    versionName = "26.09.01",
                    versionCode = 500L,
                    signingFingerprint = null,
                    at = 1L,
                ).isUpdateAvailable
        }

        assertTrue(offered("nightly"))
        assertFalse(offered("v2.0.0"))
    }

    @Test
    fun a_stable_installed_over_a_nightly_snapshot_does_not_lend_it_its_version_code() {
        val result =
            app(
                latestVersion = "nightly-0.1.3-1060-gabcdef1-20261228-120000",
                latestVersionCode = null,
            ).confirmInstall(
                tag = "v0.1.4",
                assetName = "a",
                assetUrl = "u",
                versionName = "0.1.4",
                versionCode = 5L,
                signingFingerprint = null,
                at = 1L,
            )
        assertEquals(null, result.latestVersionCode)
    }

    @Test
    fun installedNightlyIsNotOfferedBackOnTheNextScan() {
        val offeredWithNightlyAvailable =
            app(
                installedVersion = "nightly",
                installedVersionCode = 400L,
                latestVersion = "nightly",
                latestVersionCode = 500L,
                isUpdateAvailable = true,
            )

        val afterInstall =
            offeredWithNightlyAvailable.confirmInstall(
                tag = "nightly",
                releaseId = 100L,
                assetId = 101L,
                releasePublishedAt = "2026-09-01T00:00:00Z",
                assetName = "a",
                assetUrl = "u",
                versionName = "26.09.01",
                versionCode = 500L,
                signingFingerprint = null,
                at = 5_000L,
            )

        val verdict =
            decideWithArbiter(
                app = afterInstall,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-01T00:00:00Z",
                matchedReleaseId = 100L,
                matchedAssetId = 101L,
                matchedVersionCode = 500L,
                isPrerelease = true,
                binding =
                    InstallBindingState.VerifiedBound(
                        releaseId = 100L,
                        assetId = 101L,
                        assetDigest = null,
                        releasePublishedAt = "2026-09-01T00:00:00Z",
                        boundAt = 5_000L,
                    ),
            )

        assertFalse(verdict)
    }

    @Test
    fun anUninstalledNightlyStaysOfferedAcrossScans() {
        val installed =
            app(
                installedVersion = "nightly",
                installedVersionCode = 400L,
                latestVersion = "nightly",
                latestVersionCode = 500L,
                isUpdateAvailable = true,
            )
        val verdict =
            decideWithArbiter(
                app = installed,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-02T00:00:00Z",
                matchedReleaseId = 200L,
                matchedAssetId = 201L,
                matchedVersionCode = 500L,
                isPrerelease = true,
                binding =
                    InstallBindingState.VerifiedBound(
                        releaseId = 100L,
                        assetId = 101L,
                        assetDigest = null,
                        releasePublishedAt = "2026-09-01T00:00:00Z",
                        boundAt = 1_000L,
                    ),
            )

        assertTrue(verdict)
    }

    @Test
    fun confirmInstallClearsUpdateFlagWhenSnapshotMissing() {
        val result =
            app(latestVersion = null, latestVersionCode = null).confirmInstall(
                tag = "1.0.0",
                assetName = "a",
                assetUrl = "u",
                versionName = "1.0.0",
                versionCode = 100L,
                signingFingerprint = null,
                at = 1L,
            )
        assertFalse(result.isUpdateAvailable)
        assertEquals(100L, result.latestVersionCode)
    }

    @Test
    fun confirmInstallClearsFlagWhenSameTagCarriesNewerCode() {
        val result =
            app(latestVersion = "2.0.0", latestVersionCode = 200L).confirmInstall(
                tag = "2.0.0",
                assetName = "a",
                assetUrl = "u",
                versionName = "2.0.0",
                versionCode = 201L,
                signingFingerprint = null,
                at = 1L,
            )
        assertFalse(result.isUpdateAvailable)
        assertEquals(201L, result.latestVersionCode)
    }

    @Test
    fun stageInstallHandoffKeepsParkedMetadataAndOldBaseline() {
        val result =
            app().stageInstall(
                releaseId = 701L,
                assetId = 702L,
                assetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                startedAt = 1L,
                pendingInstallVersionCode = 200L,
            )
        assertTrue(result.isPendingInstall)
        assertEquals("1.0.0", result.installedVersion)
        assertEquals(100L, result.installedVersionCode)
        assertEquals("/data/parked.apk", result.pendingInstallFilePath)
        assertEquals("2.0.0", result.pendingInstallVersion)
        assertEquals("sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437", result.pendingInstallAssetDigest)
    }

    @Test
    fun confirmInstallDoesNotTouchCheckZoneSnapshot() {
        val result =
            app().confirmInstall(
                tag = "2.0.0",
                assetName = "a",
                assetUrl = "u",
                versionName = "2.0.0",
                versionCode = 200L,
                signingFingerprint = null,
                at = 1L,
            )
        assertEquals("2.0.0", result.latestVersion)
        assertEquals("app-2.0.0.apk", result.latestAssetName)
        assertEquals("2026-08-01T00:00:00Z", result.latestReleasePublishedAt)
        assertEquals("2.0.0", result.latestVersionName)
    }

    @Test
    fun settleInstallFromSystemAdoptsTagAndClearsPending() {
        val result =
            app(isPendingInstall = true).settleInstallFromSystem(
                PendingInstallResolution.Reached(
                    resolvedTag = "2.0.0",
                    versionName = "2.0.0",
                    versionCode = 200L,
                ),
            )
        assertFalse(result.isPendingInstall)
        assertEquals("2.0.0", result.installedVersion)
        assertEquals("2.0.0", result.installedVersionName)
        assertEquals(200L, result.installedVersionCode)
        assertFalse(result.isUpdateAvailable)
        assertEquals("/data/parked.apk", result.pendingInstallFilePath)
    }

    @Test
    fun settleInstallFromSystemDropsTheBindingWhenTheInstallDidNotLand() {
        val result =
            app(latestVersionCode = 300L)
                .copy(
                    installedReleaseId = 7001L,
                    installedAssetId = 7002L,
                    installedAssetDigest = "sha256:2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881",
                ).settleInstallFromSystem(
                    PendingInstallResolution.Reached(
                        resolvedTag = "2.0.0",
                        versionName = "2.0.0",
                        versionCode = 200L,
                    ),
                )
        assertEquals(null, result.installedReleaseId)
        assertEquals(null, result.installedAssetId)
        assertEquals(null, result.installedAssetDigest)
    }

    @Test
    fun settleInstallFromSystemKeepsTheBindingWhenThereWasNoTarget() {
        val result =
            app(latestVersionCode = null)
                .copy(installedReleaseId = 7001L)
                .settleInstallFromSystem(
                    PendingInstallResolution.Reached(
                        resolvedTag = "1.0.0",
                        versionName = "1.0.0",
                        versionCode = 100L,
                    ),
                )
        assertEquals(7001L, result.installedReleaseId)
    }

    @Test
    fun settleInstallFromSystemKeepsTheBindingWhenTheInstallLanded() {
        val result =
            app(installedVersionCode = 200L, latestVersionCode = 200L)
                .copy(
                    installedReleaseId = 7001L,
                    installedAssetId = 7002L,
                    installedAssetDigest = "sha256:2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881",
                ).settleInstallFromSystem(
                    PendingInstallResolution.Reached(
                        resolvedTag = "2.0.0",
                        versionName = "2.0.0",
                        versionCode = 200L,
                    ),
                )
        assertEquals(7001L, result.installedReleaseId)
    }

    @Test
    fun settleInstallFromSystemKeepsUpdateFlagWhenSnapshotNewer() {
        val result =
            app(latestVersionCode = 300L).settleInstallFromSystem(
                PendingInstallResolution.Reached(
                    resolvedTag = "2.0.0",
                    versionName = "2.0.0",
                    versionCode = 200L,
                ),
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun updateFlagIsFalseWhenSnapshotCodeIsNull() {
        val result =
            app(latestVersionCode = null).settleInstallFromSystem(
                PendingInstallResolution.Reached(
                    resolvedTag = "2.0.0",
                    versionName = "2.0.0",
                    versionCode = 100L,
                ),
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun settling_the_installed_stored_tag_without_a_build_change_clears_the_flag() {
        val settled = settleRollingTagPark(parkedRollingTagBuild())

        assertEquals("testbuild-all-prs-20261201", settled.installedVersion)
        assertEquals(7_001L, settled.installedReleaseId)
        assertEquals(7_002L, settled.installedAssetId)
        assertEquals("sha256:2a3b62b53ddb9f167b63d22202a360811ba78df015021f704d01ee9abad4169c", settled.installedAssetDigest)
        assertFalse(settled.isUpdateAvailable)
    }

    @Test
    fun settling_the_stored_tag_with_a_new_digest_keeps_the_flag() {
        val settled =
            settleRollingTagPark(
                parkedRollingTagBuild(snapshotDigest = "sha256:9ae832844d70dd5a06b8c70f3f4f68bbe1c907b116d378c9654b217d4a7b6b4c"),
            )

        assertEquals("sha256:2a3b62b53ddb9f167b63d22202a360811ba78df015021f704d01ee9abad4169c", settled.installedAssetDigest)
        assertTrue(settled.isUpdateAvailable)
    }

    @Test
    fun settling_the_stored_tag_trusts_the_digest_over_the_asset_id() {
        val settled =
            settleRollingTagPark(
                parkedRollingTagBuild(snapshotAssetId = 9_001L),
            )

        assertEquals(7_002L, settled.installedAssetId)
        assertFalse(settled.isUpdateAvailable)
    }

    @Test
    fun a_zero_snapshot_code_still_counts_as_unknown_when_settling() {
        val settled =
            settleRollingTagPark(
                parkedRollingTagBuild(snapshotCode = 0L),
            )

        assertFalse(settled.isUpdateAvailable)
    }

    @Test
    fun updateFlagIsFalseWhenSnapshotCodeIsZero() {
        val result =
            app(latestVersionCode = 0L).observeExternalInstall(
                versionName = "2.0.0",
                versionCode = 100L,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun an_external_build_below_the_snapshot_records_the_device_version() {
        val result =
            app().observeExternalInstall(
                versionName = "1.2.0",
                versionCode = 120L,
            )
        assertEquals("1.2.0", result.installedVersion)
        assertEquals("1.2.0", result.installedVersionName)
        assertEquals(120L, result.installedVersionCode)
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun observeExternalInstallAdoptsSnapshotTagOnceObservationReachesIt() {
        val result =
            app().observeExternalInstall(
                versionName = "2.0.0",
                versionCode = 200L,
            )
        assertEquals("2.0.0", result.installedVersion)
        assertEquals("2.0.0", result.installedVersionName)
        assertEquals(200L, result.installedVersionCode)
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun observeExternalInstallAdoptsSnapshotTagByNameWhenTheCodeWasCleared() {
        val result =
            app(latestVersionCode = null).observeExternalInstall(
                versionName = "2.0.0",
                versionCode = 200L,
            )
        assertEquals("2.0.0", result.installedVersion)
    }

    @Test
    fun an_external_build_the_snapshot_does_not_name_records_the_device_version() {
        val result =
            app(latestVersionCode = null).observeExternalInstall(
                versionName = "2.1.0-dev",
                versionCode = 210L,
            )
        assertEquals("2.1.0-dev", result.installedVersion)
    }

    private fun updatedPastTheNewestRelease(): InstalledApp =
        app(
            installedVersion = "v1.0.0",
            latestVersion = "v1.1.0",
            latestVersionCode = null,
        ).observeExternalInstall(
            versionName = "1.2.0",
            versionCode = 120L,
        )

    private fun isOffered(
        app: InstalledApp,
        releaseTag: String,
    ): Boolean {
        val asset =
            AssetCandidate(
                id = 501L,
                name = "app.apk",
                contentType = "application/vnd.android.package-archive",
                downloadUrl = "https://example.test/$releaseTag/app.apk",
                downloadSize = 1024L,
                downloadDigest = null,
                artifactSize = 1024L,
                artifactDigest = null,
            )
        val release =
            ReleaseCandidate(
                id = 500L,
                tagName = releaseTag,
                name = releaseTag,
                description = null,
                isPrerelease = false,
                isEffectivelyPreRelease = VersionMath.isPreReleaseTag(releaseTag),
                effectivePublishedAt = "2026-09-01T00:00:00Z",
                effectivePublishedAtEpochMs = 1_788_220_800_000L,
                assets = listOf(asset),
            )
        val batch =
            ObservationBatch(
                batchId = "test",
                observedAtMonotonicMs = 1L,
                sourceProfile = SourceContractProfile.githubDirect(),
                releases = listOf(release),
            )
        val narrowed =
            NarrowedContext(
                batch = batch,
                appOwnedReleases = listOf(release),
                installedAnchor = null,
                installedIsPreRelease = VersionMath.isPreReleaseTag(app.installedVersion),
                matchedTarget =
                    SelectedAssetMatch(
                        release = release,
                        asset = asset,
                        variantWasLost = false,
                        effectiveSortTimeIso = release.effectivePublishedAt,
                        effectiveSortTimeMs = release.effectivePublishedAtEpochMs,
                    ),
            )
        val input =
            UpdateEvaluationInput(
                app = app,
                binding = InstallBindingState.Unbound,
                systemVersionCode = app.installedVersionCode,
                canReadInstalledFile = false,
                systemVersionName = app.installedVersionName,
            )
        val decision = assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(narrowed, input))
        return decision.result.availability == UpdateAvailability.UpdateAvailable
    }

    @Test
    fun an_external_update_past_the_newest_release_is_not_offered_that_release() {
        val observed = updatedPastTheNewestRelease()

        assertEquals("1.2.0", observed.installedVersion)
        assertFalse(observed.isUpdateAvailable)
        assertFalse(isOffered(observed, "v1.1.0"))
        assertFalse(isOffered(observed, "v1.2.0"))
    }

    @Test
    fun a_newer_release_is_offered_after_an_external_update() {
        assertTrue(isOffered(updatedPastTheNewestRelease(), "v1.3.0"))
    }

    @Test
    fun going_back_outside_the_app_offers_the_newest_release_again() {
        val observed =
            updatedPastTheNewestRelease().observeExternalInstall(
                versionName = "1.0.5",
                versionCode = 105L,
            )

        assertEquals("1.0.5", observed.installedVersion)
        assertTrue(observed.isUpdateAvailable)
        assertTrue(isOffered(observed, "v1.1.0"))
    }

    @Test
    fun a_row_without_a_snapshot_follows_the_device_back() {
        val observed =
            app(
                installedVersion = "v2.0.0",
                installedVersionName = "2.0.0",
                installedVersionCode = 200L,
                latestVersion = null,
                latestVersionCode = null,
            ).observeExternalInstall(
                versionName = "1.0.0",
                versionCode = 100L,
            )

        assertEquals("1.0.0", observed.installedVersion)
        assertTrue(isOffered(observed, "v2.0.0"))
    }

    @Test
    fun a_repository_that_names_builds_unlike_its_tags_keeps_the_installed_tag() {
        val observed =
            app(
                installedVersion = "v5.0.1",
                installedVersionName = "19.16.39",
                latestVersion = "v5.0.2",
                latestVersionCode = null,
            ).observeExternalInstall(
                versionName = "19.16.40",
                versionCode = 191_640L,
            )

        assertEquals("v5.0.1", observed.installedVersion)
        assertTrue(isOffered(observed, "v5.0.2"))
    }

    @Test
    fun a_rolling_tag_keeps_the_installed_tag() {
        listOf("nightly", "latest").forEach { rollingTag ->
            val observed =
                app(
                    installedVersion = rollingTag,
                    latestVersion = rollingTag,
                    latestVersionCode = null,
                ).observeExternalInstall(
                    versionName = "1.2.0",
                    versionCode = 120L,
                )

            assertEquals(rollingTag, observed.installedVersion)
        }
    }

    // The digit in the hash reads as version 1, which would otherwise match the name 1.0.0.
    @Test
    fun a_commit_hash_tag_keeps_the_installed_tag() {
        val observed =
            app(
                installedVersion = "a1b2c3d",
                latestVersion = "a9f3e21",
                latestVersionCode = null,
            ).observeExternalInstall(
                versionName = "1.1.0",
                versionCode = 110L,
            )

        assertEquals("a1b2c3d", observed.installedVersion)
    }

    @Test
    fun an_unreadable_version_name_keeps_the_installed_tag() {
        listOf(SystemPackageInfo.UNKNOWN_VERSION_NAME, "", " ", null).forEach { versionName ->
            val observed =
                app(
                    installedVersion = "v1.0.0",
                    latestVersion = "v1.1.0",
                    latestVersionCode = null,
                ).observeExternalInstall(
                    versionName = versionName,
                    versionCode = 120L,
                )

            assertEquals("v1.0.0", observed.installedVersion)
        }
    }

    @Test
    fun the_installed_version_written_another_way_keeps_its_tag() {
        listOf("2.0.0-beta", "v2.0.0-beta", "2.0.0-BETA").forEach { versionName ->
            listOf("v1.9.0", "v2.0.0-beta").forEach { latestTag ->
                val observed =
                    app(
                        installedVersion = "v2.0.0-beta",
                        installedVersionName = "2.0.0-beta",
                        latestVersion = latestTag,
                        latestVersionCode = null,
                    ).observeExternalInstall(
                        versionName = versionName,
                        versionCode = 201L,
                    )

                assertEquals("v2.0.0-beta", observed.installedVersion)
                assertFalse(isOffered(observed, "v2.0.0-beta"))
            }
        }
    }

    @Test
    fun an_external_build_that_only_adds_a_suffix_keeps_the_installed_tag() {
        listOf("1.1.0-foss", "1.1.0-1001-gbb40a7307").forEach { versionName ->
            val observed =
                app(
                    installedVersion = "v1.1.0",
                    installedVersionName = "1.1.0",
                    latestVersion = "v1.1.0",
                    latestVersionCode = null,
                ).observeExternalInstall(
                    versionName = versionName,
                    versionCode = 125L,
                )

            assertEquals("v1.1.0", observed.installedVersion)
            assertFalse(isOffered(observed, "v1.1.0"))
        }
    }

    @Test
    fun a_newer_code_with_a_lower_name_keeps_the_tag() {
        listOf(200L, null).forEach { latestVersionCode ->
            val observed =
                app(
                    installedVersion = "v2.0.0",
                    installedVersionName = "2.0.0",
                    installedVersionCode = 200L,
                    latestVersion = "v2.0.0",
                    latestVersionCode = latestVersionCode,
                ).observeExternalInstall(
                    versionName = "2.0.0-dev",
                    versionCode = 205L,
                )

            assertEquals("v2.0.0", observed.installedVersion)
            assertFalse(isOffered(observed, "v2.0.0"))
            assertTrue(isOffered(observed, "v2.1.0"))
        }
    }

    @Test
    fun a_version_name_in_another_case_is_ordered_like_its_tag() {
        val observed =
            app(
                installedVersion = "v1.1.0-beta.1",
                installedVersionName = "1.1.0-BETA.1",
                latestVersion = "v1.1.0-beta.1",
                latestVersionCode = null,
            ).observeExternalInstall(
                versionName = "1.1.0-BETA.2",
                versionCode = 120L,
            )

        assertFalse(isOffered(observed, "v1.1.0-beta.1"))
        assertFalse(isOffered(observed, "v1.1.0-beta.2"))
        assertTrue(isOffered(observed, "v1.1.0-beta.3"))
    }

    @Test
    fun external_install_clears_asset_name_url_and_bound_timestamp() {
        val bound =
            app().copy(
                installedReleaseId = 7001L,
                installedAssetId = 7002L,
                installedAssetDigest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                installedReleasePublishedAt = "2026-08-01T00:00:00Z",
                installedAssetName = "app-1.0.0.apk",
                installedAssetUrl = "https://dl/app-1.0.0.apk",
                boundAt = 2_000L,
            )

        val observed =
            bound.observeExternalInstall(
                versionName = "1.5.0",
                versionCode = 150L,
            )

        assertNull(observed.installedAssetName)
        assertNull(observed.installedAssetUrl)
        assertNull(observed.boundAt)
        assertNull(observed.installedReleaseId)
        assertNull(observed.installedAssetId)
        assertNull(observed.installedAssetDigest)
        assertNull(observed.installedReleasePublishedAt)
    }

    @Test
    fun scanAfterAdoptedExternalUpdateIsQuiet() {
        val observed =
            app(latestVersionCode = null).observeExternalInstall(
                versionName = "2.0.0",
                versionCode = 200L,
            )
        val verdict =
            decideWithArbiter(
                app = observed,
                matchedTag = "2.0.0",
                matchedPublishedAt = "2026-09-01T00:00:00Z",
                isPrerelease = false,
            )
        assertFalse(verdict)
    }

    @Test
    fun observeExternalInstallDetectsDowngradeAsUpdateAvailable() {
        val result =
            app(latestVersionCode = 200L).observeExternalInstall(
                versionName = "0.9.0",
                versionCode = 50L,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun markAndClearPendingTouchOnlyPendingFlag() {
        val marked =
            app().stageInstall(
                releaseId = 7001L,
                assetId = 7002L,
                assetDigest = "sha256:9834876dcfb05cb167a5c24953eba58c4ac89b1adf57f28f2f9d09af107ee8f0",
            )
        assertTrue(marked.isPendingInstall)
        assertEquals("/data/parked.apk", marked.pendingInstallFilePath)

        val cleared = app(isPendingInstall = true).clearInstall()
        assertFalse(cleared.isPendingInstall)
    }

    @Test
    fun stageDownloadedArtifactCombinesPendingAndCheckZonesWithoutMutatingInstalled() {
        val result =
            app().stageDownloadedArtifact(
                DownloadedArtifact(
                    filePath = "/data/parked.apk",
                    releaseTag = "nightly",
                    releaseId = 7001L,
                    assetId = 7002L,
                    assetName = "app-nightly.apk",
                    assetUrl = "https://dl/app-nightly.apk",
                    assetDigest = "sha256:9834876dcfb05cb167a5c24953eba58c4ac89b1adf57f28f2f9d09af107ee8f0",
                    versionName = "26.09.01",
                    versionCode = 999L,
                ),
            )
        assertEquals("nightly", result.latestVersion)
        assertEquals("app-nightly.apk", result.latestAssetName)
        assertEquals("https://dl/app-nightly.apk", result.latestAssetUrl)
        assertEquals("26.09.01", result.latestVersionName)
        assertEquals(999L, result.latestVersionCode)
        assertEquals("1.0.0", result.installedVersion)
        assertEquals(100L, result.installedVersionCode)
        assertTrue(result.isPendingInstall)
        assertEquals("/data/parked.apk", result.pendingInstallFilePath)
    }

    @Test
    fun migratedVersionInfoAlignsBothSides() {
        val result =
            app().withMigratedVersionInfo(
                versionName = "1.5.0",
                versionCode = 150L,
            )
        assertEquals("1.5.0", result.installedVersionName)
        assertEquals(150L, result.installedVersionCode)
        assertEquals("1.5.0", result.latestVersionName)
        assertEquals(150L, result.latestVersionCode)
        assertEquals("1.0.0", result.installedVersion)
        assertEquals("2.0.0", result.latestVersion)
    }

    @Test
    fun normalizeInstalledTagAlignsTagAndForwardsTheVerdict() {
        val result =
            app(installedVersion = "1.9.0", isUpdateAvailable = true).normalizeInstalledTag(
                tag = "2.0.0",
                isUpdateAvailable = true,
            )
        assertEquals("2.0.0", result.installedVersion)
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun normalizeInstalledTagKeepsAClearedVerdictCleared() {
        val result =
            app(installedVersion = "1.9.0", isUpdateAvailable = false).normalizeInstalledTag(
                tag = "2.0.0",
                isUpdateAvailable = false,
            )
        assertEquals("2.0.0", result.installedVersion)
        assertFalse(result.isUpdateAvailable)
        assertEquals(200L, result.latestVersionCode)
    }

    @Test
    fun normalizeInstalledTagLeavesPendingAndSnapshotFieldsUntouched() {
        val result =
            app(latestVersion = "3.0.0", latestVersionCode = 300L, isPendingInstall = true)
                .normalizeInstalledTag(tag = "2.0.0", isUpdateAvailable = false)
        assertEquals("2.0.0", result.installedVersion)
        assertTrue(result.isPendingInstall)
        assertEquals("2.0.0", result.pendingInstallVersion)
        assertEquals("3.0.0", result.latestVersion)
        assertEquals(300L, result.latestVersionCode)
    }

    @Test
    fun settleInstallFromSystemAdoptsTheParkedTagWhenTheInstallReachedTarget() {
        val result =
            app(
                installedVersion = "1.0.0",
                latestVersion = "3.0.0",
                latestVersionCode = 300L,
                isPendingInstall = true,
            ).settleInstallFromSystem(
                PendingInstallResolution.Reached(
                    resolvedTag = "2.0.0",
                    versionName = "1.5.0",
                    versionCode = 300L,
                ),
            )
        assertEquals("2.0.0", result.installedVersion)
        assertFalse(result.isPendingInstall)
    }

    @Test
    fun settleInstallFromSystemAdoptsTheParkedTagWhenTheNameMovedWithoutACode() {
        val result =
            app(
                installedVersion = "1.0.0",
                latestVersion = "2.0.0",
                latestVersionCode = null,
                isPendingInstall = true,
            ).settleInstallFromSystem(
                PendingInstallResolution.Reached(
                    resolvedTag = "2.0.0",
                    versionName = "2.0.0",
                    versionCode = 100L,
                ),
            )
        assertEquals("2.0.0", result.installedVersion)
        assertFalse(result.isPendingInstall)
    }

    @Test
    fun externalInstallFlagIsNotFooledByAStaleInstalledTag() {
        val afterExternalInstall =
            app(installedVersion = "1.0.0", latestVersion = "2.0.0", latestVersionCode = null)

        val preFix =
            decideWithArbiter(
                app = afterExternalInstall.copy(installedVersionCode = 200L),
                matchedTag = "2.0.0",
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                isPrerelease = false,
            )
        assertTrue(preFix)

        assertFalse(
            afterExternalInstall.snapshotStillNamesNewerBuild(
                installedCode = 200L,
                installedVersion = "2.0.0",
            ),
        )
    }

    @Test
    fun externalInstallFlagStillReportsANewerRelease() {
        val refreshed =
            app(
                installedVersion = "2.0.0",
                latestVersion = "3.0.0",
                latestVersionCode = null,
                latestVersionName = "3.0.0",
            )
        assertTrue(
            refreshed.snapshotStillNamesNewerBuild(
                installedCode = 200L,
                installedVersion = "2.0.0",
            ),
        )
    }

    @Test
    fun snapshotComparisonRaisesTheFlagWhenTheBaselineSurvivedButTheCodeDidNot() {
        val drifted = app(latestVersion = "3.0.0", latestVersionCode = null)
        assertTrue(
            drifted.snapshotStillNamesNewerBuild(
                installedCode = 200L,
                installedVersion = "2.0.0",
            ),
        )
        assertFalse(
            drifted.snapshotStillNamesNewerBuild(
                installedCode = 300L,
                installedVersion = "3.0.0",
            ),
        )
    }

    @Test
    fun unhandedSameVersionCodeParkWithDifferentDigestReturnsKeep() {
        val unhanded =
            parkedRollingTagBuild(
                storedDigest = "sha256:86a8224a64673908bb336eb52cd2cd061616c1c5fd195fbdf97ec7fca0966c37",
                snapshotDigest = "sha256:f05cd591884778474ea9e1d6ae0493b061b749e21ec581377024c1eeaae92fff",
            ).copy(
                pendingInstallVersion = "testbuild-all-prs-20261218",
                pendingInstallAssetDigest = "sha256:f05cd591884778474ea9e1d6ae0493b061b749e21ec581377024c1eeaae92fff",
                pendingInstallStartedAt = null,
            )
        val resolution =
            unhanded.pendingInstallResolution(
                info(updatedAt = 1_797_000_178_122L, versionName = "1.9.4", versionCode = 23L),
            )
        assertEquals(PendingInstallResolution.Keep, resolution)
    }

    @Suppress("LongParameterList")
    private fun decideWithArbiter(
        app: InstalledApp,
        matchedTag: String,
        matchedPublishedAt: String,
        matchedReleaseId: Long = 200L,
        matchedAssetId: Long = 201L,
        matchedVersionCode: Long? = null,
        isPrerelease: Boolean = false,
        binding: InstallBindingState = InstallBindingState.Unbound,
    ): Boolean {
        val epochMs = VersionMath.parsePublishedAtToInstant(matchedPublishedAt)?.toEpochMilliseconds()
        val asset =
            AssetCandidate(
                id = matchedAssetId,
                name = "app-$matchedTag.apk",
                contentType = "application/vnd.android.package-archive",
                downloadUrl = "https://example.invalid/app-$matchedTag.apk",
                downloadSize = 1024L,
                downloadDigest = null,
                artifactSize = 1024L,
                artifactDigest = null,
                versionCode = matchedVersionCode,
            )
        val release =
            ReleaseCandidate(
                id = matchedReleaseId,
                tagName = matchedTag,
                name = matchedTag,
                description = null,
                isPrerelease = isPrerelease,
                isEffectivelyPreRelease = isPrerelease,
                effectivePublishedAt = matchedPublishedAt,
                effectivePublishedAtEpochMs = epochMs,
                assets = listOf(asset),
            )
        val batch =
            ObservationBatch(
                batchId = "test-batch",
                observedAtMonotonicMs = 1L,
                sourceProfile = SourceContractProfile.githubDirect(),
                releases = listOf(release),
            )
        val narrowed =
            NarrowedContext(
                batch = batch,
                appOwnedReleases = listOf(release),
                installedAnchor = null,
                installedIsPreRelease = VersionMath.isPreReleaseTag(app.installedVersion),
                matchedTarget = SelectedAssetMatch(release, asset, false, matchedPublishedAt, epochMs),
            )
        val decision =
            assertIs<ArbiterDecision.Final>(
                UpdateArbiter.decide(
                    narrowed = narrowed,
                    state =
                        UpdateEvaluationInput(
                            app = app,
                            binding = binding,
                            systemVersionCode = app.installedVersionCode,
                            canReadInstalledFile = false,
                        ),
                ),
            )
        return decision.result.availability == UpdateAvailability.UpdateAvailable
    }

    @Test
    fun observeExternalInstall_preserves_unknown_nightly_flag_and_evaluates_comparable_versions() {
        val nightly =
            app(
                installedVersion = "nightly",
                latestVersion = "nightly",
                isUpdateAvailable = false,
            )
        assertEquals(
            false,
            nightly.observeExternalInstall(versionName = "26.09.01", versionCode = 501L).isUpdateAvailable,
        )
        val semverUpToDate =
            app(installedVersion = "1.0.0", latestVersion = "1.1.0", isUpdateAvailable = true)
                .observeExternalInstall(versionName = "1.1.0", versionCode = 0L)
        assertEquals(false, semverUpToDate.isUpdateAvailable)
        val semverBehind =
            app(installedVersion = "0.9.0", latestVersion = "1.1.0", isUpdateAvailable = false)
                .observeExternalInstall(versionName = "1.0.0", versionCode = 0L)
        assertEquals(true, semverBehind.isUpdateAvailable)
        val codeBehind =
            app(installedVersion = "0.9.0", latestVersion = "1.1.0", latestVersionCode = 110L, isUpdateAvailable = false)
                .observeExternalInstall(versionName = "1.0.0", versionCode = 100L)
        assertEquals(true, codeBehind.isUpdateAvailable)
        val codeCaughtUp =
            app(installedVersion = "1.0.0", latestVersion = "1.1.0", latestVersionCode = 110L, isUpdateAvailable = true)
                .observeExternalInstall(versionName = "1.1.0", versionCode = 110L)
        assertEquals(false, codeCaughtUp.isUpdateAvailable)
    }

    @Test
    fun apkInstallGate_enforces_package_signer_and_versionCode_with_overrides() {
        val existing =
            app(installedVersion = "2.0.0", installedVersionCode = 200L)
                .copy(signingFingerprint = "AA:BB:CC")
        val sameApk =
            zed.rainxch.core.domain.model.apk.ApkPackageInfo(
                packageName = existing.packageName,
                versionName = "2.1.0",
                versionCode = 210L,
                appName = "App",
                signingFingerprint = "aa:bb:cc",
            )
        assertEquals(
            ApkInstallDecision.Proceed,
            ApkInstallGate.evaluate(existing.packageName, existing, sameApk),
        )
        assertEquals(
            ApkInstallDecision.Proceed,
            ApkInstallGate.evaluate(existing.packageName, existing, null),
        )
        assertIs<ApkInstallDecision.PackageMismatch>(
            ApkInstallGate.evaluate(
                existing.packageName,
                existing,
                sameApk.copy(packageName = "dev.bikram.filepipe.gh"),
            ),
        )
        assertEquals(
            ApkInstallDecision.Proceed,
            ApkInstallGate.evaluate(null, null, sameApk.copy(packageName = "com.monorepo.sibling")),
        )
        assertIs<ApkInstallDecision.SignerConflict>(
            ApkInstallGate.evaluate(existing.packageName, existing, sameApk.copy(signingFingerprint = "DD:EE:FF")),
        )
        assertEquals(
            ApkInstallDecision.Proceed,
            ApkInstallGate.evaluate(
                existing.packageName,
                existing,
                sameApk.copy(signingFingerprint = "DD:EE:FF"),
                allowSignerOverride = true,
            ),
        )
        assertIs<ApkInstallDecision.VersionCodeDowngrade>(
            ApkInstallGate.evaluate(existing.packageName, existing, sameApk.copy(versionCode = 150L)),
        )
        assertEquals(
            ApkInstallDecision.Proceed,
            ApkInstallGate.evaluate(existing.packageName, existing, sameApk.copy(versionCode = 150L), allowDowngrade = true),
        )
    }

    @Test
    fun stageDownloadedArtifact_inherits_same_release_publishedAt_and_updates_cross_release_ids() {
        val base =
            app(installedVersion = "1.0.0", latestVersion = "2.0.0").copy(
                latestReleaseId = 200L,
                latestAssetId = 2001L,
                latestReleasePublishedAt = "2026-12-01T00:00:00Z",
            )
        val sameRelease =
            base.stageDownloadedArtifact(
                DownloadedArtifact(
                    filePath = "/tmp/app-2.0.0.apk",
                    releaseTag = "2.0.0",
                    releaseId = 200L,
                    assetId = 2002L,
                    assetName = "app-2.0.0.apk",
                    assetUrl = "https://example.test/2.0.0.apk",
                    assetDigest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    versionName = "2.0.0",
                    versionCode = 200L,
                ),
            )
        assertEquals("2026-12-01T00:00:00Z", sameRelease.latestReleasePublishedAt)
        assertEquals("2026-12-01T00:00:00Z", sameRelease.pendingInstallReleasePublishedAt)
        assertEquals(2002L, sameRelease.latestAssetId)

        val crossRelease =
            base.stageDownloadedArtifact(
                DownloadedArtifact(
                    filePath = "/tmp/app-2.1.0.apk",
                    releaseTag = "2.1.0",
                    releaseId = 210L,
                    assetId = 2101L,
                    assetName = "app-2.1.0.apk",
                    assetUrl = "https://example.test/2.1.0.apk",
                    versionName = "2.1.0",
                    versionCode = 210L,
                ),
            )
        assertEquals(210L, crossRelease.latestReleaseId)
        assertEquals(2101L, crossRelease.latestAssetId)
        assertEquals(null, crossRelease.latestReleasePublishedAt)
        assertEquals(false, base.copy(isUpdateAvailable = true, updateCheckEnabled = false).hasActualUpdate())
    }

    @Test
    fun a_waiting_file_hides_the_update_only_while_it_is_the_build_on_offer() {
        val digestA = "sha256:" + "a".repeat(64)
        val digestB = "sha256:" + "b".repeat(64)
        val parked =
            app(installedVersion = "1.0.0", latestVersion = "2.0.0").copy(
                isUpdateAvailable = true,
                isPendingInstall = true,
                latestAssetName = "app.apk",
                pendingInstallVersion = "v2.0.0",
                pendingInstallAssetName = "app.apk",
            )
        assertEquals(false, parked.hasActualUpdate())
        assertEquals(false, parked.copy(pendingInstallVersion = null).hasActualUpdate())

        val newerOnOffer = parked.copy(latestVersion = "2.1.0")
        assertEquals(true, newerOnOffer.hasActualUpdate())
        assertEquals(false, newerOnOffer.copy(updateCheckEnabled = false).hasActualUpdate())
        assertEquals(false, newerOnOffer.copy(installedVersion = "").hasActualUpdate())
        assertEquals(
            false,
            newerOnOffer
                .copy(
                    pendingInstallReleasePublishedAt = "2026-12-20T00:00:00Z",
                    latestReleasePublishedAt = "2026-12-01T00:00:00Z",
                ).hasActualUpdate(),
        )

        val rebuilt = parked.copy(pendingInstallAssetDigest = digestA, latestAssetDigest = digestB)
        assertEquals(true, rebuilt.hasActualUpdate())
        assertEquals(false, rebuilt.copy(latestAssetDigest = digestA, pendingInstallAssetId = 1L, latestAssetId = 2L).hasActualUpdate())
        assertEquals(false, rebuilt.copy(detectAssetRebuildsInRelease = false).hasActualUpdate())
        assertEquals(false, rebuilt.copy(latestAssetName = "app-arm64.apk").hasActualUpdate())
        assertEquals(true, parked.copy(pendingInstallAssetId = 1L, latestAssetId = 2L).hasActualUpdate())
    }

    @Test
    fun a_waiting_file_newer_than_the_last_check_is_never_hidden_by_the_older_offer() {
        val digestA = "sha256:" + "a".repeat(64)
        val digestB = "sha256:" + "b".repeat(64)
        val waiting =
            app(installedVersion = "1.0.0", latestVersion = "1.1.0").copy(
                isUpdateAvailable = true,
                isPendingInstall = true,
                latestAssetName = "app.apk",
                latestReleasePublishedAt = "2026-12-01T00:00:00Z",
                pendingInstallVersion = "1.2.0-beta1",
                pendingInstallAssetName = "app.apk",
            )
        assertEquals(false, waiting.hasActualUpdate(), "the release was picked in Details, its time is unknown")
        assertEquals(
            false,
            waiting.copy(pendingInstallReleasePublishedAt = "2026-11-01T00:00:00Z").hasActualUpdate(),
            "a later patch of the older line does not replace the newer version",
        )
        assertEquals(true, waiting.copy(latestVersion = "1.2.0").hasActualUpdate())

        val unordered = waiting.copy(latestVersion = "build-abc", pendingInstallVersion = "build-xyz")
        assertEquals(false, unordered.hasActualUpdate(), "nothing says which one is newer")
        assertEquals(true, unordered.copy(pendingInstallReleasePublishedAt = "2026-11-01T00:00:00Z").hasActualUpdate())

        val rebuilt =
            waiting.copy(
                latestVersion = "nightly",
                pendingInstallVersion = "nightly",
                latestAssetId = 100L,
                latestAssetDigest = digestA,
                pendingInstallAssetId = 200L,
                pendingInstallAssetDigest = digestB,
            )
        assertEquals(false, rebuilt.isParkedBuildRepublished, "the waiting file is the replacement")
        assertEquals(false, rebuilt.hasActualUpdate())
        assertEquals(true, rebuilt.copy(latestAssetId = 300L).hasActualUpdate())
    }
}
