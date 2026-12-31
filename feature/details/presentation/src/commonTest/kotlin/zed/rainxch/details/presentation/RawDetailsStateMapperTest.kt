package zed.rainxch.details.presentation

import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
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

    @Test
    fun pending_install_is_ready_when_db_parked_apk_matches_selected_release() {
        val asset = asset(id = 20L, name = "app-1.1.apk")
        val release = release(id = 2L, description = null, tagName = "v1.1", assets = listOf(asset))
        val app =
            installedApp(
                pendingInstallFilePath = "/tmp/app-1.1.apk",
                pendingInstallReleaseId = 2L,
                pendingInstallAssetId = 20L,
                pendingInstallAssetName = "app-1.1.apk",
            )

        val state =
            RawDetailsState(
                selectedRelease = release,
                allReleases = listOf(release),
                primaryAsset = asset,
                installedApp = app,
            ).toView()

        assertTrue(state.isPendingInstallReady)
    }

    @Test
    fun pending_install_is_ready_when_orchestrator_is_awaiting_install_for_selected_asset() {
        val asset = asset(id = 20L, name = "app-1.1.apk")
        val release = release(id = 2L, description = null, tagName = "v1.1", assets = listOf(asset))

        val state =
            RawDetailsState(
                selectedRelease = release,
                allReleases = listOf(release),
                primaryAsset = asset,
                installedApp = installedApp(pendingInstallFilePath = null),
                awaitingInstallTag = "v1.1",
                awaitingInstallAssetName = "app-1.1.apk",
            ).toView()

        assertTrue(state.isPendingInstallReady)
    }

    @Test
    fun pending_install_is_not_ready_when_awaiting_install_targets_different_release() {
        val asset = asset(id = 20L, name = "app-1.1.apk")
        val release = release(id = 2L, description = null, tagName = "v1.1", assets = listOf(asset))

        val state =
            RawDetailsState(
                selectedRelease = release,
                allReleases = listOf(release),
                primaryAsset = asset,
                awaitingInstallTag = "v1.0",
                awaitingInstallAssetName = "app-1.0.apk",
            ).toView()

        assertFalse(state.isPendingInstallReady)
    }

    private fun asset(
        id: Long,
        name: String,
    ): GithubAsset =
        GithubAsset(
            id = id,
            name = name,
            contentType = "application/vnd.android.package-archive",
            size = 1024L,
            downloadUrl = "https://example.org/$name",
        )

    private fun installedApp(
        pendingInstallFilePath: String?,
        pendingInstallReleaseId: Long? = null,
        pendingInstallAssetId: Long? = null,
        pendingInstallAssetName: String? = null,
    ): InstalledApp =
        InstalledApp(
            packageName = "com.example.app",
            repoId = 1L,
            repoName = "app",
            repoOwner = "owner",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = "Kotlin",
            repoUrl = "https://github.com/owner/app",
            installedVersion = "v1.0",
            installedAssetName = "app-1.0.apk",
            installedAssetUrl = null,
            latestVersion = "v1.1",
            latestAssetName = "app-1.1.apk",
            latestAssetUrl = null,
            latestAssetSize = null,
            appName = "App",
            installSource = InstallSource.THIS_APP,
            installedAt = 0L,
            lastCheckedAt = 0L,
            lastUpdatedAt = 0L,
            isUpdateAvailable = true,
            isPendingInstall = pendingInstallFilePath != null,
            pendingInstallFilePath = pendingInstallFilePath,
            pendingInstallVersion = if (pendingInstallFilePath != null) "v1.1" else null,
            pendingInstallAssetName = pendingInstallAssetName,
            pendingInstallReleaseId = pendingInstallReleaseId,
            pendingInstallAssetId = pendingInstallAssetId,
            signingFingerprint = null,
            systemArchitecture = "arm64-v8a",
            fileExtension = "apk",
        )

    private fun release(
        id: Long,
        description: String?,
        tagName: String = "v1.0.$id",
        assets: List<GithubAsset> = emptyList(),
    ): GithubRelease =
        GithubRelease(
            id = id,
            tagName = tagName,
            name = null,
            publishedAt = "2026-01-01T00:00:00Z",
            description = description,
            assets = assets,
            tarballUrl = "",
            zipballUrl = "",
            htmlUrl = "",
        )
}
