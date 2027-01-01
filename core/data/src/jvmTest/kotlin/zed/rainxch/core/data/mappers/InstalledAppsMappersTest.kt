package zed.rainxch.core.data.mappers

import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.utils.RepoIdCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class InstalledAppsMappersTest {
    @Test
    fun a_codeberg_app_stored_without_its_host_gets_it_back() {
        val app = storedApp(repoId = RepoIdCodec.encode("codeberg.org", 42L), repoUrl = "https://codeberg.org/owner/repo")

        assertEquals("codeberg.org", app.toDomain().sourceHost)
    }

    @Test
    fun a_github_app_has_no_host() {
        val app = storedApp(repoId = 42L, repoUrl = "https://github.com/owner/repo")

        assertNull(app.toDomain().sourceHost)
    }

    private fun storedApp(
        repoId: Long,
        repoUrl: String,
    ): InstalledAppEntity =
        InstalledAppEntity(
            packageName = "com.example.app",
            repoId = repoId,
            repoName = "repo",
            repoOwner = "owner",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = repoUrl,
            installedVersion = "1.0.0",
            installedAssetName = null,
            installedAssetUrl = null,
            latestVersion = null,
            latestAssetName = null,
            latestAssetUrl = null,
            latestAssetSize = null,
            appName = "App",
            installSource = InstallSource.THIS_APP,
            signingFingerprint = null,
            installedAt = 0L,
            lastCheckedAt = 0L,
            lastUpdatedAt = 0L,
            isUpdateAvailable = false,
            systemArchitecture = "AARCH64",
            fileExtension = "apk",
        )
}
