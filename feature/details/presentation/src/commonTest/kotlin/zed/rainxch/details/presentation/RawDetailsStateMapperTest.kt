package zed.rainxch.details.presentation

import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.details.presentation.model.DownloadStage
import zed.rainxch.details.presentation.model.TranslationState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RawDetailsStateMapperTest {
    @Test
    fun the_readme_section_renders_the_translation_while_it_is_shown() {
        val state =
            RawDetailsState(
                readmeMarkdown = "# Original",
                readmeLanguage = "en",
                aboutTranslation =
                    TranslationState(
                        translatedText = "# Übersetzt",
                        isShowingTranslation = true,
                        targetLanguageCode = "de",
                        targetLanguageDisplayName = "German",
                    ),
            ).toView()

        assertEquals("# Übersetzt", state.readmeMarkdown)
        assertEquals("German", state.readmeLanguage)
    }

    @Test
    fun the_readme_section_keeps_the_original_when_the_translation_is_hidden() {
        val state =
            RawDetailsState(
                readmeMarkdown = "# Original",
                readmeLanguage = "en",
                aboutTranslation =
                    TranslationState(
                        translatedText = "# Übersetzt",
                        isShowingTranslation = false,
                        targetLanguageCode = "de",
                        targetLanguageDisplayName = "German",
                    ),
            ).toView()

        assertEquals("# Original", state.readmeMarkdown)
        assertEquals("en", state.readmeLanguage)
    }

    @Test
    fun the_release_section_renders_the_translated_notes_while_they_are_shown() {
        val release = release(id = 1, description = "Fixes a crash")
        val state =
            RawDetailsState(
                selectedRelease = release,
                allReleases = listOf(release),
                whatsNewTranslation =
                    TranslationState(
                        translatedText = "Behebt einen Absturz",
                        isShowingTranslation = true,
                        targetLanguageCode = "de",
                        targetLanguageDisplayName = "German",
                    ),
            ).toView()

        assertEquals("Behebt einen Absturz", state.selectedRelease?.description)
        assertEquals("Fixes a crash", release.description)
    }

    @Test
    fun the_release_section_keeps_the_original_without_a_visible_translation() {
        val release = release(id = 1, description = "Fixes a crash")
        val state =
            RawDetailsState(
                selectedRelease = release,
                allReleases = listOf(release),
                whatsNewTranslation =
                    TranslationState(
                        translatedText = "Behebt einen Absturz",
                        isShowingTranslation = false,
                    ),
            ).toView()

        assertEquals("Fixes a crash", state.selectedRelease?.description)
    }

    @Test
    fun an_absent_translation_leaves_the_release_notes_empty() {
        val release = release(id = 1, description = null)
        val state =
            RawDetailsState(
                selectedRelease = release,
                allReleases = listOf(release),
            ).toView()

        assertNull(state.selectedRelease?.description)
    }

    @Test
    fun isDownloading_and_isInstalling_are_derived_exclusively_from_downloadStage() {
        val idle = RawDetailsState(downloadStage = DownloadStage.IDLE).toView()
        assertFalse(idle.isDownloading)
        assertFalse(idle.isInstalling)

        val downloading = RawDetailsState(downloadStage = DownloadStage.DOWNLOADING).toView()
        assertTrue(downloading.isDownloading)
        assertFalse(downloading.isInstalling)

        val verifying = RawDetailsState(downloadStage = DownloadStage.VERIFYING).toView()
        assertFalse(verifying.isDownloading)
        assertTrue(verifying.isInstalling)

        val installing = RawDetailsState(downloadStage = DownloadStage.INSTALLING).toView()
        assertFalse(installing.isDownloading)
        assertTrue(installing.isInstalling)
    }

    @Test
    fun canSwitchToStable_falls_back_to_installedVersion_preRelease_tag_when_out_of_window() {
        val stable = release(id = 1, tagName = "v1.0.0", isPrerelease = false, description = null)
        val state =
            RawDetailsState(
                installedApp = installedApp(version = "v2.0.0-beta.1", versionName = "2.0.0-beta.1"),
                allReleases = listOf(stable),
                latestStableHasInstallableAsset = true,
            ).toView()

        assertTrue(state.canSwitchToStable)
    }

    @Test
    fun canSwitchToStable_falls_back_to_installedVersionName_and_respects_stable_match() {
        val stable = release(id = 1, tagName = "v1.0.0", isPrerelease = false, description = null)
        val viaVersionName =
            RawDetailsState(
                installedApp = installedApp(version = "2.0.0", versionName = "2.0.0-rc1"),
                allReleases = listOf(stable),
                latestStableHasInstallableAsset = true,
            ).toView()
        assertTrue(viaVersionName.canSwitchToStable)

        val matchedStable = release(id = 2, tagName = "v1.1.0", isPrerelease = false, description = null)
        val respectsMatch =
            RawDetailsState(
                installedApp = installedApp(version = "v1.1.0", versionName = "1.1.0-rc1"),
                allReleases = listOf(matchedStable, stable),
                latestStableHasInstallableAsset = true,
            ).toView()
        assertFalse(respectsMatch.canSwitchToStable)
    }

    private fun installedApp(
        version: String,
        versionName: String?,
    ): InstalledApp =
        InstalledApp(
            packageName = "com.acme.demo",
            repoId = 1L,
            repoName = "demo",
            repoOwner = "acme",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = "Kotlin",
            repoUrl = "https://github.com/acme/demo",
            installedVersion = version,
            installedAssetName = "demo.apk",
            installedAssetUrl = "https://example.invalid/demo.apk",
            latestVersion = "v1.0.0",
            latestAssetName = "demo.apk",
            latestAssetUrl = "https://example.invalid/demo.apk",
            latestAssetSize = 1024L,
            appName = "Demo",
            installSource = InstallSource.THIS_APP,
            installedAt = 1L,
            lastCheckedAt = 1L,
            lastUpdatedAt = 1L,
            isUpdateAvailable = false,
            signingFingerprint = null,
            systemArchitecture = "arm64-v8a",
            fileExtension = "apk",
            installedVersionName = versionName,
        )

    @Test
    fun turning_off_the_icon_colors_reaches_the_screen_state() {
        assertTrue(RawDetailsState().toView().seedColorsEnabled)
        assertFalse(RawDetailsState(seedColorsEnabled = false).toView().seedColorsEnabled)
    }

    @Test
    fun the_readme_translate_button_follows_the_last_target_then_the_device() {
        val fresh = RawDetailsState(deviceLanguageCode = "zh-TW")
        val translated = fresh.copy(aboutTranslation = TranslationState(targetLanguageCode = "de"))

        assertEquals("zh-TW", fresh.toView().readmeTranslationTarget)
        assertEquals("de", translated.toView().readmeTranslationTarget)
    }

    private fun release(
        id: Long,
        description: String?,
        tagName: String = "v1.0.$id",
        isPrerelease: Boolean = false,
    ): GithubRelease =
        GithubRelease(
            id = id,
            tagName = tagName,
            name = null,
            publishedAt = "2026-01-01T00:00:00Z",
            description = description,
            assets = emptyList(),
            tarballUrl = "",
            zipballUrl = "",
            htmlUrl = "",
            isPrerelease = isPrerelease,
        )
}
