package zed.rainxch.details.presentation.utils

import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowsZipTest {
    private fun release(
        publishedAt: String,
        vararg assets: String,
        isPrerelease: Boolean = false,
    ) = GithubRelease(
        id = 1,
        tagName = "v1.0",
        name = null,
        publishedAt = publishedAt,
        description = null,
        assets = assets.map { GithubAsset(id = 1, name = it, contentType = "", size = 1, downloadUrl = "") },
        tarballUrl = "",
        zipballUrl = "",
        htmlUrl = "",
        isPrerelease = isPrerelease,
    )

    private fun zipsAmong(vararg names: String) = likelyWindowsZips(release("2026-09-01T00:00:00Z", *names).assets).map { it.name }

    private fun hasCurrentInstaller(vararg releases: GithubRelease) = hasCurrentInstaller(releases.toList()) { it.endsWith(".exe") }

    @Test
    fun files_named_for_windows_come_before_the_rest() {
        assertEquals(
            listOf("app-win-x64.zip", "app-windows-arm64.ZIP"),
            zipsAmong("app-win-x64.zip", "app-windows-arm64.ZIP", "app-linux.zip", "templates.zip", "app-win64.7z"),
        )
        assertEquals(listOf("app-portable.zip"), zipsAmong("app-portable.zip", "app-macos.zip", "app-src.zip"))
        assertEquals(emptyList(), zipsAmong("app-linux.zip", "app-win-symbols.zip", "app.dmg"))
    }

    @Test
    fun an_installer_a_year_behind_no_longer_counts() {
        val zipOnly = release("2026-09-01T00:00:00Z", "app-win64.zip")
        assertTrue(hasCurrentInstaller(zipOnly, release("2026-01-01T00:00:00Z", "setup.exe")))
        assertFalse(hasCurrentInstaller(zipOnly, release("2024-01-01T00:00:00Z", "setup.exe")))
        assertFalse(hasCurrentInstaller(zipOnly))
        assertFalse(hasCurrentInstaller())
    }

    @Test
    fun a_newer_pre_release_does_not_age_the_installer() {
        val beta = release("2026-09-01T00:00:00Z", "app-win64.zip", isPrerelease = true)
        assertTrue(hasCurrentInstaller(beta, release("2024-01-01T00:00:00Z", "setup.exe")))
    }
}
