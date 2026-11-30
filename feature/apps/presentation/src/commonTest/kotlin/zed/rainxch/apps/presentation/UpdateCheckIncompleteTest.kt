package zed.rainxch.apps.presentation

import zed.rainxch.apps.presentation.model.AppItem
import zed.rainxch.apps.presentation.model.InstalledAppUi
import zed.rainxch.apps.presentation.model.showsUpdateCheckIncomplete
import zed.rainxch.core.domain.model.installation.InstallSource
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdateCheckIncompleteTest {
    @Test
    fun an_incomplete_check_on_an_app_that_still_checks_is_shown() {
        val item = appItem(updateCheckIncomplete = true)

        assertTrue(item.showsUpdateCheckIncomplete)
    }

    @Test
    fun a_known_update_outranks_an_incomplete_check() {
        val item =
            appItem(
                updateCheckIncomplete = true,
                isUpdateAvailable = true,
            )

        assertFalse(item.showsUpdateCheckIncomplete)
    }

    @Test
    fun an_app_that_ignores_updates_shows_nothing() {
        val item =
            appItem(
                updateCheckIncomplete = true,
                updateCheckEnabled = false,
            )

        assertFalse(item.showsUpdateCheckIncomplete)
    }

    @Test
    fun a_pending_install_shows_nothing() {
        val item =
            appItem(
                updateCheckIncomplete = true,
                isPendingInstall = true,
            )

        assertFalse(item.showsUpdateCheckIncomplete)
    }

    private fun appItem(
        updateCheckIncomplete: Boolean,
        isUpdateAvailable: Boolean = false,
        updateCheckEnabled: Boolean = true,
        isPendingInstall: Boolean = false,
    ): AppItem =
        AppItem(
            installedApp =
                InstalledAppUi(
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
                    updateCheckEnabled = updateCheckEnabled,
                    systemArchitecture = "arm64-v8a",
                    fileExtension = "apk",
                    isPendingInstall = isPendingInstall,
                ),
            updateCheckIncomplete = updateCheckIncomplete,
        )
}
