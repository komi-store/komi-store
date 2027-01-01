@file:Suppress("MagicNumber")

package zed.rainxch.apps.presentation

import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import zed.rainxch.apps.presentation.mappers.toAppItem
import zed.rainxch.apps.presentation.model.InstalledAppUi
import zed.rainxch.apps.presentation.model.VersionLabel
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.update.UpdateAdvisory
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.apps_recheck_pending
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppItemDowngradeGuardTest {
    @Test
    fun linked_dual_numbered_update_is_not_flagged_as_downgrade() =
        runBlocking {
            val linkedApp =
                sampleUiApp(
                    installedVersion = "19.16.39",
                    latestVersion = "v5.0.2",
                    isUpdateAvailable = true,
                    isPendingInstall = false,
                )
            val item = linkedApp.toAppItem()
            assertFalse(item.isVersionDowngrade, "valid update for linked dual-numbered app must not be marked downgrade")
        }

    @Test
    fun up_to_date_app_with_older_cached_latest_does_not_surface_downgrade() =
        runBlocking {
            val upToDateApp =
                sampleUiApp(
                    installedVersion = "v2.0.0",
                    latestVersion = "v1.9.0",
                    isUpdateAvailable = false,
                    isPendingInstall = false,
                )
            val item = upToDateApp.toAppItem()
            assertFalse(item.isVersionDowngrade)
            assertNull(item.versionTargetVersion)
        }

    @Test
    fun pending_install_of_older_tag_still_flags_downgrade() =
        runBlocking {
            val parkedDowngrade =
                sampleUiApp(
                    installedVersion = "v2.0.0",
                    latestVersion = "v2.0.0",
                    isUpdateAvailable = false,
                    isPendingInstall = true,
                    pendingInstallVersion = "v1.8.0",
                )
            val item = parkedDowngrade.toAppItem()
            assertTrue(item.isVersionDowngrade)
        }

    @Test
    fun explicit_downgrade_advisory_is_preserved() =
        runBlocking {
            val advisoryApp =
                sampleUiApp(
                    installedVersion = "v2.0.0-beta.1",
                    latestVersion = "v1.9.0",
                    isUpdateAvailable = false,
                    isPendingInstall = false,
                    advisory = UpdateAdvisory.DOWNGRADE_REQUIRED,
                )
            val item = advisoryApp.toAppItem()
            assertTrue(item.isVersionDowngrade)
        }

    @Test
    fun an_update_found_under_the_old_setting_says_that_a_recheck_is_pending() =
        runBlocking {
            val offered =
                sampleUiApp(
                    installedVersion = "v1.0.0",
                    latestVersion = "v2.0.0",
                    isUpdateAvailable = true,
                    isPendingInstall = false,
                )
            val mark = getString(Res.string.apps_recheck_pending)

            val settled = offered.toAppItem().versionLabel
            assertFalse(mark in settled.target.orEmpty())
            val rechecking = offered.toAppItem(isRecheckPending = true).versionLabel
            val label = rechecking.target.orEmpty()
            assertTrue("v2.0.0" in label && mark in label, "the update stays on offer and names the open check: $label")
        }

    @Test
    fun an_app_without_an_update_keeps_its_version_while_a_recheck_is_pending() =
        runBlocking {
            val linked =
                sampleUiApp(
                    installedVersion = "v1.0.0",
                    latestVersion = "v1.0.0",
                    isUpdateAvailable = false,
                    isPendingInstall = false,
                )

            val label = linked.toAppItem(isRecheckPending = true).idleVersionLabel.text
            assertTrue("v1.0.0" in label && getString(Res.string.apps_recheck_pending) in label, label)
        }

    @Test
    fun a_waiting_first_install_shows_only_its_own_version() =
        runBlocking {
            val waiting =
                sampleUiApp(
                    installedVersion = "",
                    latestVersion = "v2.0.0",
                    isUpdateAvailable = false,
                    isPendingInstall = true,
                ).copy(pendingInstallVersion = "v2.0.0")

            assertEquals(VersionLabel("v2.0.0"), waiting.toAppItem().versionLabel)
        }

    @Suppress("LongParameterList")
    private fun sampleUiApp(
        installedVersion: String,
        latestVersion: String?,
        isUpdateAvailable: Boolean,
        isPendingInstall: Boolean,
        pendingInstallVersion: String? = null,
        advisory: UpdateAdvisory? = null,
    ): InstalledAppUi =
        InstalledAppUi(
            packageName = "com.example.linked",
            repoId = 1L,
            repoName = "repo",
            repoOwner = "owner",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://github.com/owner/repo",
            installedVersion = installedVersion,
            installedAssetName = null,
            installedAssetUrl = null,
            latestVersion = latestVersion,
            latestAssetName = null,
            latestAssetUrl = null,
            latestAssetSize = null,
            appName = "LinkedApp",
            installSource = InstallSource.MANUAL,
            installedAt = 1L,
            lastCheckedAt = 1L,
            lastUpdatedAt = 1L,
            isUpdateAvailable = isUpdateAvailable,
            signingFingerprint = null,
            systemArchitecture = "AARCH64",
            fileExtension = "apk",
            isPendingInstall = isPendingInstall,
            pendingInstallVersion = pendingInstallVersion,
            advisory = advisory,
        )
}
