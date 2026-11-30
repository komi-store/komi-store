package zed.rainxch.details.presentation

import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.details.presentation.components.HeaderStatus
import zed.rainxch.details.presentation.components.headerStatusOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HeaderStatusTest {
    @Test
    fun no_installed_app_has_no_status() {
        assertNull(headerStatusOf(app = null, showAppSwitcher = false))
    }

    @Test
    fun a_pending_install_outranks_every_other_state() {
        val app =
            app(
                isPendingInstall = true,
                isUpdateAvailable = true,
            )

        assertEquals(
            HeaderStatus.Pending,
            headerStatusOf(app, showAppSwitcher = true, updateCheckIncomplete = true),
        )
    }

    @Test
    fun a_known_update_outranks_an_incomplete_check() {
        val app = app(isUpdateAvailable = true)

        assertEquals(
            HeaderStatus.Update,
            headerStatusOf(app, showAppSwitcher = true, updateCheckIncomplete = true),
        )
    }

    @Test
    fun an_incomplete_check_without_an_update_shows_unknown() {
        val app = app()

        assertEquals(
            HeaderStatus.Unknown,
            headerStatusOf(app, showAppSwitcher = false, updateCheckIncomplete = true),
        )
    }

    @Test
    fun the_app_switcher_does_not_hide_an_incomplete_check() {
        val app = app()

        assertEquals(
            HeaderStatus.Unknown,
            headerStatusOf(app, showAppSwitcher = true, updateCheckIncomplete = true),
        )
    }

    @Test
    fun the_app_switcher_still_hides_a_plain_install() {
        val app = app()

        assertNull(headerStatusOf(app, showAppSwitcher = true))
    }

    @Test
    fun a_plain_install_shows_installed() {
        val app = app()

        assertEquals(
            HeaderStatus.Installed,
            headerStatusOf(app, showAppSwitcher = false),
        )
    }

    private fun app(
        isPendingInstall: Boolean = false,
        isUpdateAvailable: Boolean = false,
    ): InstalledApp =
        InstalledApp(
            packageName = "zed.rainxch.test",
            repoId = 1L,
            repoName = "test",
            repoOwner = "zed",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://github.com/zed/test",
            installedVersion = "1.0.0",
            installedAssetName = null,
            installedAssetUrl = null,
            latestVersion = null,
            latestAssetName = null,
            latestAssetUrl = null,
            latestAssetSize = null,
            appName = "Test",
            installSource = InstallSource.MANUAL,
            installedAt = 0L,
            lastCheckedAt = 0L,
            lastUpdatedAt = 0L,
            isUpdateAvailable = isUpdateAvailable,
            signingFingerprint = null,
            systemArchitecture = "arm64-v8a",
            fileExtension = "apk",
            isPendingInstall = isPendingInstall,
        )
}
