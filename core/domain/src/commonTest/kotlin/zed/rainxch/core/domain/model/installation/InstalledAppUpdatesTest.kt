package zed.rainxch.core.domain.model.installation

import zed.rainxch.core.domain.utils.UpdateVerdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
                .clearPending()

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
                assetDigest = "sha256:abc",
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
    fun a_settled_identity_adopts_the_parked_release_timestamp() {
        val parked =
            app(latestVersionCode = 200L).copy(
                isPendingInstall = true,
                pendingInstallReleaseId = 7L,
                pendingInstallAssetId = 8L,
                pendingInstallAssetDigest = "sha256:abc",
                pendingInstallReleasePublishedAt = "2026-10-01T00:00:00Z",
            )

        val settled = parked.withSettledInstallIdentity(versionCode = 200L)

        assertEquals("2026-10-01T00:00:00Z", settled.installedReleasePublishedAt)
        assertEquals(null, settled.pendingInstallReleasePublishedAt)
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
                assetName = "a",
                assetUrl = "u",
                versionName = "26.09.01",
                versionCode = 500L,
                signingFingerprint = null,
                at = 5_000L,
            )

        val verdict =
            UpdateVerdict.decide(
                installed =
                    UpdateVerdict.Installed(
                        tag = afterInstall.installedVersion,
                        versionCode = afterInstall.installedVersionCode,
                    ),
                stored =
                    UpdateVerdict.Stored(
                        latestTag = afterInstall.latestVersion,
                        latestVersionCode = afterInstall.latestVersionCode,
                        publishedAt = "2026-09-01T00:00:00Z",
                        wasUpdateAvailable = afterInstall.isUpdateAvailable,
                    ),
                matched =
                    UpdateVerdict.Matched(
                        tag = "nightly",
                        publishedAt = "2026-09-01T00:00:00Z",
                        isPrerelease = true,
                    ),
                skippedTag = null,
            )

        assertFalse(verdict.isUpdateAvailable)
    }

    @Test
    fun anUninstalledNightlyStaysOfferedAcrossScans() {
        val verdict =
            UpdateVerdict.decide(
                installed =
                    UpdateVerdict.Installed(tag = "nightly", versionCode = 400L),
                stored =
                    UpdateVerdict.Stored(
                        latestTag = "nightly",
                        latestVersionCode = 500L,
                        publishedAt = "2026-09-01T00:00:00Z",
                        wasUpdateAvailable = true,
                    ),
                matched =
                    UpdateVerdict.Matched(
                        tag = "nightly",
                        publishedAt = "2026-09-01T00:00:00Z",
                        isPrerelease = true,
                    ),
                skippedTag = null,
            )

        assertTrue(verdict.isUpdateAvailable)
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
    fun confirmInstallPendingHandoffKeepsParkedMetadata() {
        val result =
            app().confirmInstall(
                tag = "2.0.0",
                assetName = "a",
                assetUrl = "u",
                versionName = "2.0.0",
                versionCode = 200L,
                signingFingerprint = null,
                isPending = true,
                at = 1L,
            )
        assertTrue(result.isPendingInstall)
        assertEquals("/data/parked.apk", result.pendingInstallFilePath)
        assertEquals("2.0.0", result.pendingInstallVersion)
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
    fun resolvePendingFromSystemAdoptsTagAndClearsPending() {
        val result =
            app(isPendingInstall = true).resolvePendingFromSystem(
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
    fun resolvePendingFromSystemDropsTheBindingWhenTheInstallDidNotLand() {
        val result =
            app(latestVersionCode = 300L)
                .copy(
                    installedReleaseId = 7001L,
                    installedAssetId = 7002L,
                    installedAssetDigest = "sha256:x",
                ).resolvePendingFromSystem(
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
    fun resolvePendingFromSystemKeepsTheBindingWhenThereWasNoTarget() {
        val result =
            app(latestVersionCode = null)
                .copy(installedReleaseId = 7001L)
                .resolvePendingFromSystem(
                    PendingInstallResolution.Reached(
                        resolvedTag = "1.0.0",
                        versionName = "1.0.0",
                        versionCode = 100L,
                    ),
                )
        assertEquals(7001L, result.installedReleaseId)
    }

    @Test
    fun resolvePendingFromSystemKeepsTheBindingWhenTheInstallLanded() {
        val result =
            app(installedVersionCode = 200L, latestVersionCode = 200L)
                .copy(
                    installedReleaseId = 7001L,
                    installedAssetId = 7002L,
                    installedAssetDigest = "sha256:x",
                ).resolvePendingFromSystem(
                    PendingInstallResolution.Reached(
                        resolvedTag = "2.0.0",
                        versionName = "2.0.0",
                        versionCode = 200L,
                    ),
                )
        assertEquals(7001L, result.installedReleaseId)
    }

    @Test
    fun resolvePendingFromSystemKeepsUpdateFlagWhenSnapshotNewer() {
        val result =
            app(latestVersionCode = 300L).resolvePendingFromSystem(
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
            app(latestVersionCode = null).resolvePendingFromSystem(
                PendingInstallResolution.Reached(
                    resolvedTag = "2.0.0",
                    versionName = "2.0.0",
                    versionCode = 100L,
                ),
            )
        assertFalse(result.isUpdateAvailable)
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
        val verdict =
            UpdateVerdict.decide(
                installed =
                    UpdateVerdict.Installed(
                        tag = app.installedVersion,
                        versionCode = app.installedVersionCode,
                        versionName = app.installedVersionName,
                    ),
                stored =
                    UpdateVerdict.Stored(
                        latestTag = app.latestVersion,
                        latestVersionCode = app.latestVersionCode,
                        publishedAt = "2026-09-01T00:00:00Z",
                        wasUpdateAvailable = app.isUpdateAvailable,
                    ),
                matched = UpdateVerdict.Matched(tag = releaseTag, publishedAt = "2026-09-01T00:00:00Z", isPrerelease = false),
                skippedTag = null,
            )
        return verdict.isUpdateAvailable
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
    fun scanAfterAdoptedExternalUpdateIsQuiet() {
        val observed =
            app(latestVersionCode = null).observeExternalInstall(
                versionName = "2.0.0",
                versionCode = 200L,
            )
        val verdict =
            UpdateVerdict.decide(
                installed = UpdateVerdict.Installed(observed.installedVersion, observed.installedVersionCode),
                stored =
                    UpdateVerdict.Stored(
                        latestTag = observed.latestVersion,
                        latestVersionCode = observed.latestVersionCode,
                        publishedAt = "2026-09-01T00:00:00Z",
                        wasUpdateAvailable = observed.isUpdateAvailable,
                    ),
                matched = UpdateVerdict.Matched(tag = "2.0.0", publishedAt = "2026-09-01T00:00:00Z", isPrerelease = false),
                skippedTag = null,
            )
        assertFalse(verdict.isUpdateAvailable)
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
            app().markPending(
                releaseId = 7001L,
                assetId = 7002L,
                assetDigest = "sha256:aaa",
            )
        assertTrue(marked.isPendingInstall)
        assertEquals("/data/parked.apk", marked.pendingInstallFilePath)

        val cleared = app(isPendingInstall = true).clearPending()
        assertFalse(cleared.isPendingInstall)
    }

    @Test
    fun withLatestSnapshotWritesOnlyCheckZone() {
        val result =
            app().withLatestSnapshot(
                version = "nightly",
                assetName = "app-nightly.apk",
                assetUrl = "https://dl/app-nightly.apk",
                versionName = "26.09.01",
                versionCode = 999L,
            )
        assertEquals("nightly", result.latestVersion)
        assertEquals("app-nightly.apk", result.latestAssetName)
        assertEquals("https://dl/app-nightly.apk", result.latestAssetUrl)
        assertEquals("26.09.01", result.latestVersionName)
        assertEquals(999L, result.latestVersionCode)
        assertEquals("1.0.0", result.installedVersion)
        assertEquals(100L, result.installedVersionCode)
        assertFalse(result.isPendingInstall)
    }

    @Test
    fun chainedPreInstallHandoffCombinesBothZones() {
        val result =
            app()
                .markPending(
                    releaseId = 7001L,
                    assetId = 7002L,
                    assetDigest = "sha256:aaa",
                ).withLatestSnapshot(
                    version = "3.0.0",
                    assetName = "a3",
                    assetUrl = "u3",
                    versionName = "3.0.0",
                    versionCode = 300L,
                )
        assertTrue(result.isPendingInstall)
        assertEquals("3.0.0", result.latestVersion)
        assertEquals("1.0.0", result.installedVersion)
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
    fun resolvePendingFromSystemAdoptsTheParkedTagWhenTheInstallReachedTarget() {
        val result =
            app(
                installedVersion = "1.0.0",
                latestVersion = "3.0.0",
                latestVersionCode = 300L,
                isPendingInstall = true,
            ).resolvePendingFromSystem(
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
    fun resolvePendingFromSystemAdoptsTheParkedTagWhenTheNameMovedWithoutACode() {
        val result =
            app(
                installedVersion = "1.0.0",
                latestVersion = "2.0.0",
                latestVersionCode = null,
                isPendingInstall = true,
            ).resolvePendingFromSystem(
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
            UpdateVerdict.decide(
                installed = UpdateVerdict.Installed("1.0.0", 200L),
                stored =
                    UpdateVerdict.Stored(
                        latestTag = "2.0.0",
                        latestVersionCode = null,
                        publishedAt = "2026-08-01T00:00:00Z",
                        wasUpdateAvailable = false,
                    ),
                matched = UpdateVerdict.Matched("2.0.0", "2026-08-01T00:00:00Z", false),
                skippedTag = null,
            )
        assertTrue(preFix.isUpdateAvailable)

        assertFalse(
            afterExternalInstall.externalInstallUpdateFlag(
                newVersionName = "2.0.0",
                newVersionCode = 200L,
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
            refreshed.externalInstallUpdateFlag(
                newVersionName = "2.0.0",
                newVersionCode = 200L,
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
}
