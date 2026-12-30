@file:Suppress("MagicNumber")

package zed.rainxch.apps.presentation

import kotlinx.coroutines.runBlocking
import zed.rainxch.apps.presentation.mappers.toAppItem
import zed.rainxch.apps.presentation.model.InstalledAppUi
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.update.UpdateAdvisory
import kotlin.test.Test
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
