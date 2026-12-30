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
    ): SystemPackageInfo =
        SystemPackageInfo(
            packageName = "com.example.app",
            versionName = versionName,
            versionCode = versionCode,
            isInstalled = true,
            signingFingerprint = "SHA",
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
