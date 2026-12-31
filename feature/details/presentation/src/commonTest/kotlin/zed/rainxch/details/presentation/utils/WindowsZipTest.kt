package zed.rainxch.details.presentation.utils

import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.details.domain.model.WindowsZip
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowsZipTest {
    private fun release(
        publishedAt: String,
        vararg assets: String,
        tag: String = "v1.0",
        isPrerelease: Boolean = false,
    ) = GithubRelease(
        id = 1,
        tagName = tag,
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

    private fun hasCurrentInstaller(vararg releases: GithubRelease) = hasCurrentInstaller(releases.toList())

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
    fun the_confirmed_file_wins_over_other_zips_in_every_release() {
        val confirmed = WindowsZip(tag = "2026.05.27", fileNames = listOf("snapshot_2026-05-27_12-59.zip"))
        val newest = release("2026-05-27T00:00:00Z", "snapshot_2026-05-27_12-59.zip", "x64dbg-pluginsdk.zip", tag = "2026.05.27")
        val older = release("2026-01-02T00:00:00Z", "snapshot_2026-01-02_10-11.zip", "x64dbg-pluginsdk.zip", tag = "2026.01.02")

        assertEquals(listOf("snapshot_2026-05-27_12-59.zip"), windowsZipsIn(newest, confirmed).map { it.name })
        val sdkOnly = release("2026-01-01T00:00:00Z", "x64dbg-pluginsdk.zip", tag = "2026.01.01")
        assertEquals(listOf("snapshot_2026-01-02_10-11.zip"), windowsZipsIn(older, confirmed).map { it.name })
        assertEquals(emptyList(), windowsZipsIn(sdkOnly, confirmed))
    }

    @Test
    fun files_the_server_did_not_open_count_when_they_are_of_the_same_family() {
        val confirmed = WindowsZip(tag = "v1.5.0", fileNames = listOf("bun-windows-aarch64.zip"))
        val release = release("2026-05-27T00:00:00Z", "bun-windows-aarch64.zip", "bun-windows-x64.zip", "bun-linux-x64.zip", tag = "v1.5.0")

        assertEquals(listOf("bun-windows-aarch64.zip", "bun-windows-x64.zip"), windowsZipsIn(release, confirmed).map { it.name })
    }

    @Test
    fun another_edition_the_server_did_not_open_is_left_out() {
        val opened = listOf("C++_QFluentWidgets_Qt5.zip", "PyQt-Fluent-Widgets-Gallery-Qt5.zip", "PyQt-Fluent-Widgets-Gallery.zip")
        val names = opened + "PyQt-Fluent-Widgets-Pro-Gallery.zip"
        val release = release("2026-05-27T00:00:00Z", *names.toTypedArray(), tag = "v1.7.0")

        assertEquals(opened, windowsZipsIn(release, WindowsZip(tag = "v1.7.0", fileNames = opened)).map { it.name })
    }

    @Test
    fun an_msix_the_server_did_not_name_is_left_out() {
        val assets = release("2026-05-27T00:00:00Z", "app-x64.msix", "app-x64.zip").assets

        fun namesFor(vararg confirmed: String) = assets.withoutRefusedMsix(WindowsZip("v1.0", confirmed.toList())).map { it.name }
        assertEquals(listOf("app-x64.zip"), namesFor("app-x64.zip"))
        assertEquals(listOf("app-x64.msix", "app-x64.zip"), namesFor("app-x64.msix"))
        assertEquals(assets, assets.withoutRefusedMsix(null))
    }

    @Test
    fun only_a_setup_file_in_a_stable_release_is_a_current_installer() {
        val stable = release("2026-08-01T00:00:00Z", "app-win64.zip", "app.msix")
        assertFalse(hasCurrentInstaller(release("2026-09-01T00:00:00Z", "setup.exe", isPrerelease = true), stable))
        assertTrue(hasCurrentInstaller(release("2026-09-01T00:00:00Z", "setup.msi"), stable))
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
