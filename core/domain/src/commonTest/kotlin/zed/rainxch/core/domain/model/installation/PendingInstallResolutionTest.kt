package zed.rainxch.core.domain.model.installation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PendingInstallResolutionTest {
    @Test
    fun noSystemAnswerKeepsThePark() {
        assertEquals(
            PendingInstallResolution.Keep,
            parked().pendingInstallResolution(null),
        )
    }

    @Test
    fun aSystemBelowTheTargetKeepsThePark() {
        assertEquals(
            PendingInstallResolution.Keep,
            parked().pendingInstallResolution(system("1.0.0", 100L)),
        )
    }

    @Test
    fun aMovedNameDoesNotOverrideACodeThatIsStillBelowTheTarget() {
        assertEquals(
            PendingInstallResolution.Keep,
            parked().pendingInstallResolution(system("2.0.0", 100L)),
        )
    }

    @Test
    fun theTargetOnTheSystemConverges() {
        val reached =
            parked().pendingInstallResolution(system("2.0.0", 200L))
                as? PendingInstallResolution.Reached
        assertNotNull(reached)
        assertEquals("2.0.0", reached.resolvedTag)
        assertEquals("2.0.0", reached.versionName)
        assertEquals(200L, reached.versionCode)
    }

    @Test
    fun aSystemAheadOfTheTargetConverges() {
        assertTrue(
            parked().pendingInstallResolution(system("3.0.0", 300L))
                is PendingInstallResolution.Reached,
        )
    }

    @Test
    fun theTagFallsBackToTheLatestVersionWhenTheParkCarriesNone() {
        val reached =
            parked(pendingInstallVersion = null)
                .pendingInstallResolution(system("2.5.0", 200L)) as? PendingInstallResolution.Reached
        assertNotNull(reached)
        assertEquals("2.0.0", reached.resolvedTag)
    }

    @Test
    fun aCodeLessTargetKeepsTheParkWhileTheNameIsUnchanged() {
        assertEquals(
            PendingInstallResolution.Keep,
            parked(latestVersionCode = null).pendingInstallResolution(system("1.0.0", 100L)),
        )
    }

    @Test
    fun aCodeLessTargetKeepsTheParkWhenTheSystemReportsNoName() {
        assertEquals(
            PendingInstallResolution.Keep,
            parked(latestVersionCode = null)
                .pendingInstallResolution(system(SystemPackageInfo.UNKNOWN_VERSION_NAME, 100L)),
        )
    }

    @Test
    fun aCodeLessTargetConvergesOnAMovedName() {
        val reached =
            parked(latestVersionCode = null)
                .pendingInstallResolution(system("2.0.0", 100L)) as? PendingInstallResolution.Reached
        assertNotNull(reached)
        assertEquals("2.0.0", reached.resolvedTag)
    }

    @Test
    fun aCodeLessTargetWithNoRecordedBaselineConvergesWhenThePackageAppears() {
        val reached =
            parked(installedVersionName = null, latestVersionCode = null)
                .pendingInstallResolution(system("2.0.0", 100L)) as? PendingInstallResolution.Reached
        assertNotNull(reached)
        assertEquals("2.0.0", reached.resolvedTag)
    }

    @Test
    fun aCodeLessTargetConvergesWhenTheSystemMatchesTheParkedTarget() {
        val reached =
            parked(
                installedVersionName = "1.6.17",
                latestVersionCode = null,
                pendingInstallVersion = "v1.6.17",
            ).pendingInstallResolution(system("1.6.17", 100L)) as? PendingInstallResolution.Reached
        assertNotNull(reached)
    }

    @Test
    fun aCodeLessTargetWithABlankNameKeepsThePark() {
        assertEquals(
            PendingInstallResolution.Keep,
            parked(latestVersionCode = null).pendingInstallResolution(system("", 100L)),
        )
    }

    // The device already runs the release the park points at: a duplicate install must settle,
    // not keep the ready-to-install row alive forever.
    @Test
    fun a_park_on_the_release_the_device_already_runs_converges() {
        assertTrue(
            parked()
                .copy(installedReleaseId = 77L, pendingInstallReleaseId = 77L)
                .pendingInstallResolution(system("1.0.0", 100L))
                is PendingInstallResolution.Reached,
        )
    }

    @Test
    fun a_park_on_the_version_the_device_already_runs_converges() {
        assertTrue(
            parked(installedVersion = "2.0.0", pendingInstallVersion = "2.0.0")
                .pendingInstallResolution(system("2.0.0", 100L))
                is PendingInstallResolution.Reached,
        )
    }

    @Test
    fun a_rolling_tag_with_the_same_name_still_keeps_the_park() {
        assertEquals(
            PendingInstallResolution.Keep,
            parked(
                installedVersion = "rolling",
                latestVersion = "rolling",
                latestVersionCode = null,
                pendingInstallVersion = "rolling",
            ).pendingInstallResolution(system("rolling", 100L)),
        )
    }

    // A park from Details writes the downloaded build into the installed fields before the system
    // installs it. Until the device reports that build, the park has to hold.
    @Test
    fun a_details_park_the_device_has_not_installed_keeps_the_park() {
        assertEquals(
            PendingInstallResolution.Keep,
            parked(installedVersion = "2.0.0", installedVersionName = "2.0.0")
                .copy(installedVersionCode = 200L, installedReleaseId = 77L, pendingInstallReleaseId = 77L)
                .pendingInstallResolution(system("1.0.0", 100L)),
        )
    }

    @Test
    fun sameVersionCodeUnhandedParkWithNewDigestStaysKeep() {
        val app =
            parked(
                installedVersion = "testbuild-all-prs-20261211",
                installedVersionName = "1.9.4",
                latestVersion = "testbuild-all-prs-20261218",
                latestVersionCode = 23L,
                pendingInstallVersion = "testbuild-all-prs-20261218",
            ).copy(
                installedVersionCode = 23L,
                installedAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                pendingInstallVersionCode = 23L,
                pendingInstallAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                pendingInstallStartedAt = null,
            )
        assertEquals(
            PendingInstallResolution.Keep,
            app.pendingInstallResolution(system("1.9.4", 23L, lastUpdateTime = 1_000L)),
        )
    }

    @Test
    fun sameVersionCodeHandedOffCancelStaysKeepAndCompletedInstallConverges() {
        val app =
            parked(
                installedVersion = "testbuild-all-prs-20261211",
                installedVersionName = "1.9.4",
                latestVersion = "testbuild-all-prs-20261218",
                latestVersionCode = 23L,
                pendingInstallVersion = "testbuild-all-prs-20261218",
            ).copy(
                installedVersionCode = 23L,
                installedAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                pendingInstallVersionCode = 23L,
                pendingInstallAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                pendingInstallStartedAt = 5_000L,
            )
        assertEquals(
            PendingInstallResolution.Keep,
            app.pendingInstallResolution(system("1.9.4", 23L, lastUpdateTime = 1_000L)),
        )
        val reached =
            app.pendingInstallResolution(system("1.9.4", 23L, lastUpdateTime = 6_000L))
                as? PendingInstallResolution.Reached
        assertNotNull(reached)
        assertEquals("testbuild-all-prs-20261218", reached.resolvedTag)
        assertEquals(23L, reached.versionCode)
    }

    @Test
    fun downgradeTargetKeepsParkWhileNewerBuildRunsAndConvergesOnceDowngraded() {
        val app =
            parked(
                installedVersion = "2.5.0",
                installedVersionName = "2.5.0",
                latestVersion = "2.5.0",
                latestVersionCode = 25L,
                pendingInstallVersion = "2.3.0",
            ).copy(
                installedVersionCode = 25L,
                pendingInstallVersionCode = 23L,
                pendingInstallStartedAt = null,
            )
        assertEquals(
            PendingInstallResolution.Keep,
            app.pendingInstallResolution(system("2.5.0", 25L, lastUpdateTime = 1_000L)),
        )
        val reached =
            app.pendingInstallResolution(system("2.3.0", 23L, lastUpdateTime = 2_000L))
                as? PendingInstallResolution.Reached
        assertNotNull(reached)
        assertEquals("2.3.0", reached.resolvedTag)
        assertEquals(23L, reached.versionCode)
    }

    @Test
    fun sameReleaseRebuildWithDifferentDigestStaysKeepUntilInstalled() {
        val app =
            parked(
                installedVersion = "1.0.0",
                installedVersionName = "1.0.0",
                latestVersion = "1.0.0",
                latestVersionCode = 100L,
                pendingInstallVersion = "1.0.0",
            ).copy(
                installedVersionCode = 100L,
                installedReleaseId = 77L,
                installedAssetDigest = "sha256:14e0ffdc8215c81da0cde40f581237ee35177ddac4f1fc7613cad3004798d25f",
                pendingInstallReleaseId = 77L,
                pendingInstallAssetDigest = "sha256:eda660b86a323682a664b46a9d7d38aab31786f8499d86753b339d1890cf511c",
                pendingInstallVersionCode = 100L,
                pendingInstallStartedAt = null,
            )
        assertEquals(
            PendingInstallResolution.Keep,
            app.pendingInstallResolution(system("1.0.0", 100L, lastUpdateTime = 1_000L)),
        )
    }

    @Test
    fun settledRetainedParkedFileSelfProvesForCleanup() {
        val retained =
            testInstalledApp(
                installedVersion = "testbuild-all-prs-20261218",
                installedVersionName = "1.9.4",
                installedVersionCode = 23L,
                latestVersion = "testbuild-all-prs-20261218",
                latestVersionCode = 23L,
                isPendingInstall = false,
                pendingInstallVersion = "testbuild-all-prs-20261218",
            ).copy(
                boundAt = 6_000L,
                pendingInstallFilePath = "/data/retained.apk",
                pendingInstallVersionCode = null,
                pendingInstallStartedAt = null,
            )
        assertTrue(
            retained.pendingInstallResolution(system("1.9.4", 23L, lastUpdateTime = 6_000L))
                is PendingInstallResolution.Reached,
        )
    }

    @Test
    fun systemAheadOfTargetUsesObservedVersionInsteadOfStaleParkedTag() {
        val app =
            parked(
                installedVersion = "1.0.0",
                latestVersion = "2.0.0",
                latestVersionCode = 200L,
                pendingInstallVersion = "2.0.0",
            ).copy(
                pendingInstallVersionCode = 200L,
                pendingInstallReleaseId = 20L,
                pendingInstallAssetDigest = "sha256:fb04dcb6970e4c3d1873de51fd5a50d7bb46b3383113602665c350ec40b5f990",
            )
        val reached =
            app.pendingInstallResolution(system("3.0.0", 300L)) as? PendingInstallResolution.Reached
        assertNotNull(reached)
        assertEquals("3.0.0", reached.resolvedTag)
        val settled = app.settleInstallFromSystem(reached, at = 9_000L)
        assertEquals("3.0.0", settled.installedVersion)
        assertEquals(null, settled.installedReleaseId)
        assertEquals(null, settled.installedAssetDigest)
        assertEquals(null, settled.installedAssetUrl)
    }

    @Test
    fun codeLessTargetPreservesParkedIdentityOnSettlement() {
        val app =
            parked(
                installedVersion = "1.0.0",
                latestVersion = "2.0.0",
                latestVersionCode = null,
                pendingInstallVersion = "2.0.0",
            ).copy(
                pendingInstallVersionCode = null,
                pendingInstallReleaseId = 55L,
                pendingInstallAssetId = 66L,
                pendingInstallAssetDigest = "sha256:13a3a67fc4165bddfcd819e2380b84e4602bdaf714684886363a67dc131c78df",
            )
        val reached =
            app.pendingInstallResolution(system("2.0.0", 100L)) as? PendingInstallResolution.Reached
        assertNotNull(reached)
        val settled = app.settleInstallFromSystem(reached, at = 8_000L)
        assertEquals(55L, settled.installedReleaseId)
        assertEquals(66L, settled.installedAssetId)
        assertEquals("sha256:13a3a67fc4165bddfcd819e2380b84e4602bdaf714684886363a67dc131c78df", settled.installedAssetDigest)
    }

    @Test
    fun cancelledDetailsInstallKeepsTheParkWithoutATargetCode() {
        val app =
            parked(
                installedVersion = "2.0.0",
                installedVersionName = "2.0.0",
                latestVersionCode = null,
                pendingInstallVersion = "v2.0.0",
            ).copy(installedVersionCode = 200L)

        assertEquals(PendingInstallResolution.Keep, app.pendingInstallResolution(system("1.0.0", 100L)))
    }

    @Test
    fun intermediateUpdateDoesNotSettleACodeLessTarget() {
        val app = parked(latestVersionCode = null)

        assertEquals(PendingInstallResolution.Keep, app.pendingInstallResolution(system("1.5.0", 150L)))
        assertTrue(app.pendingInstallResolution(system("2.1.0", 210L)) is PendingInstallResolution.Reached)
    }

    @Test
    fun aNewerSnapshotDoesNotChangeTheParkedTarget() {
        val app = parked(latestVersionCode = null, latestVersion = "3.0.0", pendingInstallVersion = "v2.0.0")

        assertTrue(app.pendingInstallResolution(system("2.0.0", 200L)) is PendingInstallResolution.Reached)
    }

    @Test
    fun a_cancelled_details_install_with_an_unchanged_code_keeps_the_park() {
        val app = detailsPark(tag = "v2.0.0", versionName = "2.0.0", versionCode = 100L)

        assertEquals(PendingInstallResolution.Keep, app.pendingInstallResolution(system("1.0.0", 100L)))
        assertTrue(app.pendingInstallResolution(system("2.0.0", 100L)) is PendingInstallResolution.Reached)
    }

    // Some repositories tag v5.0.1 and ship an APK named 19.16.39, so the tag cannot tell that
    // 19.16.38 is the older build.
    @Test
    fun a_cancelled_install_whose_apk_name_is_above_the_tag_keeps_the_park() {
        val app = detailsPark(tag = "v5.0.1", versionName = "19.16.39", versionCode = 191639L)

        assertEquals(PendingInstallResolution.Keep, app.pendingInstallResolution(system("19.16.38", 191638L)))
        assertTrue(app.pendingInstallResolution(system("19.16.39", 191639L)) is PendingInstallResolution.Reached)
    }

    @Test
    fun an_apk_name_above_the_tag_keeps_the_park_with_an_unchanged_code() {
        val app = detailsPark(tag = "v5.0.1", versionName = "19.16.39", versionCode = 100L)

        assertEquals(PendingInstallResolution.Keep, app.pendingInstallResolution(system("19.16.38", 100L)))
        assertTrue(app.pendingInstallResolution(system("19.16.39", 100L)) is PendingInstallResolution.Reached)
    }

    @Test
    fun a_lower_code_keeps_the_park_when_the_names_cannot_be_compared() {
        val app = detailsPark(tag = "v2.0.0", versionName = "summer", versionCode = 200L)

        assertEquals(PendingInstallResolution.Keep, app.pendingInstallResolution(system("spring", 100L)))
    }

    @Test
    fun a_newer_build_from_elsewhere_after_a_cancel_still_settles() {
        val app = detailsPark(tag = "v2.0.0", versionName = "2.0.0", versionCode = 200L)

        assertTrue(app.pendingInstallResolution(system("2.1.0", 210L)) is PendingInstallResolution.Reached)
        assertTrue(app.pendingInstallResolution(system("2.1.0", 200L)) is PendingInstallResolution.Reached)
    }

    @Test
    fun a_newer_build_named_below_its_tag_settles_after_a_cancel() {
        val app = detailsPark(tag = "v305", versionName = "1.4.2", versionCode = 142L)

        assertEquals(PendingInstallResolution.Keep, app.pendingInstallResolution(system("1.4.1", 141L)))
        assertTrue(app.pendingInstallResolution(system("1.4.3", 143L)) is PendingInstallResolution.Reached)
    }

    @Test
    fun a_newer_build_with_a_suffix_settles_after_a_cancel() {
        val nightly = detailsPark(tag = "v0.1.3", versionName = "0.1.3", versionCode = 103L)
        val foss = detailsPark(tag = "v2.0.0", versionName = "2.0.0", versionCode = 200L)

        assertTrue(nightly.pendingInstallResolution(system("0.1.3-1001-gbb40a7307", 1103L)) is PendingInstallResolution.Reached)
        assertTrue(foss.pendingInstallResolution(system("2.0.0-foss", 201L)) is PendingInstallResolution.Reached)
    }

    // Details writes the downloaded build into the installed fields and knows no latest code yet.
    @Test
    fun aCopyFromElsewhereDoesNotProveAFirstInstall() {
        val waiting = parked(installedVersion = "", installedVersionName = null).copy(installedVersionCode = 0L, installedAt = 1_000L)
        val sameVersion = system("2.0.0", 200L, lastUpdateTime = 900L)

        assertEquals(PendingInstallResolution.Keep, waiting.pendingInstallResolution(sameVersion))
        assertEquals(
            PendingInstallResolution.Keep,
            waiting.copy(pendingInstallStartedAt = 5_000L).pendingInstallResolution(sameVersion.copy(lastUpdateTime = 4_000L)),
        )
        assertTrue(
            waiting.pendingInstallResolution(sameVersion.copy(lastUpdateTime = 1_100L)) is PendingInstallResolution.Reached,
        )
    }

    private fun detailsPark(
        tag: String,
        versionName: String,
        versionCode: Long,
    ): InstalledApp =
        parked(
            installedVersion = tag,
            installedVersionName = versionName,
            latestVersion = null,
            latestVersionCode = null,
            pendingInstallVersion = tag,
        ).copy(installedVersionCode = versionCode)

    private fun system(
        versionName: String,
        versionCode: Long,
        lastUpdateTime: Long? = null,
    ): SystemPackageInfo =
        SystemPackageInfo(
            packageName = "com.example.app",
            versionName = versionName,
            versionCode = versionCode,
            isInstalled = true,
            signingFingerprint = "SHA",
            lastUpdateTime = lastUpdateTime,
        )

    private fun parked(
        installedVersion: String = "1.0.0",
        installedVersionName: String? = "1.0.0",
        latestVersion: String? = "2.0.0",
        latestVersionCode: Long? = 200L,
        pendingInstallVersion: String? = "2.0.0",
    ): InstalledApp =
        testInstalledApp(
            installedVersion = installedVersion,
            installedVersionName = installedVersionName,
            latestVersion = latestVersion,
            latestVersionCode = latestVersionCode,
            isPendingInstall = true,
            pendingInstallVersion = pendingInstallVersion,
        )
}
