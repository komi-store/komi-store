package zed.rainxch.core.data.mappers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ObtainiumExportMapperTest {
    @Test
    fun additional_settings_are_a_json_encoded_string() {
        val exported = app(assetFilterRegex = "^gallery-").toObtainiumApp()

        val raw = exported.additionalSettingsRaw?.jsonPrimitive
        assertTrue(raw?.isString == true)
        val settings = Json.parseToJsonElement(raw.content).jsonObject
        assertEquals("^gallery-", settings["apkFilterRegEx"]?.jsonPrimitive?.content)
        assertEquals(true, settings["includePrereleases"]?.jsonPrimitive?.boolean)
    }

    @Test
    fun kotlin_quoted_regex_is_rewritten_for_obtainium() {
        assertEquals("^[aA][pP]-", "^\\Qap-\\E".toPortableRegex())
        assertEquals("^1\\.2\\+\\(3\\)|4", "^\\Q1.2+(3)\\E|\\Q4".toPortableRegex())
        assertEquals("plain.*", "plain.*".toPortableRegex())
    }

    @Test
    fun a_rewritten_filter_still_ignores_case() {
        val filter = Regex(Regex.escape("newpipe_").toPortableRegex())
        assertTrue(filter.containsMatchIn("NewPipe_v0.27.2.apk"))
    }

    @Test
    fun older_releases_are_only_limited_for_filtered_apps() {
        assertFalse("fallbackToOlderReleases" in app().exportedSettings())
        assertEquals(
            false,
            app(assetFilterRegex = "arm64").exportedSettings()["fallbackToOlderReleases"]?.jsonPrimitive?.boolean,
        )
    }

    @Test
    fun forgejo_hosts_export_the_codeberg_source() {
        val forgejo =
            app(
                repoUrl = "https://git.disroot.org/Purify/F-Droid_Apk",
                sourceHost = "git.disroot.org",
            ).toObtainiumApp()
        assertEquals("Codeberg", forgejo.overrideSource)

        val codeberg =
            app(
                repoUrl = "https://codeberg.org/owner/repo",
                sourceHost = "codeberg.org",
            ).toObtainiumApp()
        assertEquals("Codeberg", codeberg.overrideSource)

        assertEquals("GitHub", app().toObtainiumApp().overrideSource)
    }

    @Test
    fun komi_itself_exports_the_current_repo_url() {
        val exported =
            app(
                packageName = "zed.rainxch.githubstore",
                repoUrl = "https://github.com/rainxchzed/github-store",
                repoOwner = "rainxchzed",
                repoName = "github-store",
            ).toObtainiumApp()

        assertEquals("https://github.com/komi-store/komi-store", exported.url)
        assertEquals("komi-store", exported.author)
        assertEquals("komi-store", exported.name)
    }

    private fun InstalledApp.exportedSettings(): JsonObject =
        Json
            .parseToJsonElement(
                toObtainiumApp()
                    .additionalSettingsRaw
                    ?.jsonPrimitive
                    ?.content
                    .orEmpty(),
            ).jsonObject

    private fun app(
        packageName: String = "com.example.app",
        repoUrl: String = "https://github.com/owner/repo",
        repoOwner: String = "owner",
        repoName: String = "repo",
        assetFilterRegex: String? = null,
        sourceHost: String? = null,
    ): InstalledApp =
        InstalledApp(
            packageName = packageName,
            repoId = 1L,
            repoName = repoName,
            repoOwner = repoOwner,
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = repoUrl,
            installedVersion = "1.0.0",
            installedAssetName = null,
            installedAssetUrl = null,
            latestVersion = "1.1.0",
            latestAssetName = null,
            latestAssetUrl = null,
            latestAssetSize = null,
            appName = "Example",
            installSource = InstallSource.THIS_APP,
            installedAt = 0L,
            lastCheckedAt = 0L,
            lastUpdatedAt = 0L,
            isUpdateAvailable = false,
            signingFingerprint = null,
            systemArchitecture = "arm64-v8a",
            fileExtension = "apk",
            includePreReleases = true,
            assetFilterRegex = assetFilterRegex,
            sourceHost = sourceHost,
        )
}
