package zed.rainxch.core.data.mappers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ObtainiumExportMapperTest {
    @Test
    fun additional_settings_are_a_json_encoded_string() {
        val exported = app(assetFilterRegex = "^gallery-").toObtainiumApp()

        val raw = exported.additionalSettingsRaw?.jsonPrimitive
        assertTrue(raw?.isString == true)
        val settings = Json.parseToJsonElement(raw!!.content).jsonObject
        assertEquals("^gallery-", settings["apkFilterRegEx"]?.jsonPrimitive?.content)
        assertEquals(true, settings["includePrereleases"]?.jsonPrimitive?.boolean)
    }

    @Test
    fun kotlin_quoted_regex_is_rewritten_for_obtainium() {
        assertEquals("^gallery-", "^\\Qgallery-\\E".toPortableRegex())
        assertEquals("^app\\.v1\\+x", "^\\Qapp.v1+x\\E".toPortableRegex())
        assertEquals("plain.*", "plain.*".toPortableRegex())
        assertEquals("a\\(b\\)|c", "\\Qa(b)\\E|\\Qc".toPortableRegex())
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
