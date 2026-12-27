package zed.rainxch.search.data.utils

import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.utils.assetPlatformOf
import zed.rainxch.core.domain.utils.isArchiveAsset
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowsArchiveTest {
    @Test
    fun portable_downloads_match_windows_and_all_without_becoming_installers() {
        val archives = listOf("ropy-x86_64-pc-windows-msvc.zip", "App_Win64_Portable.7Z", "app-win-x64.ZIP", "win32.zip")
        for (archive in archives) {
            assertTrue(matchesWindowsArchive(archive, DiscoveryPlatform.Windows))
            assertTrue(matchesWindowsArchive(archive, DiscoveryPlatform.All))
            assertFalse(matchesWindowsArchive(archive, DiscoveryPlatform.Android))
            assertFalse(matchesWindowsArchive(archive, DiscoveryPlatform.Macos))
            assertFalse(matchesWindowsArchive(archive, DiscoveryPlatform.Linux))
            assertTrue(isArchiveAsset(archive))
            assertNull(assetPlatformOf(archive))
        }
    }

    @Test
    fun ambiguous_names_and_support_files_do_not_advertise_windows() {
        val files =
            listOf(
                "app-x64.zip",
                "app-portable.7z",
                "app-darwin-arm64.zip",
                "app-windows-symbols.zip",
                "windows-source-code.7z",
                "app.win64.pdb.zip",
                "app-windows.zip.sha256",
            )
        for (file in files) {
            assertFalse(matchesWindowsArchive(file, DiscoveryPlatform.Windows))
            assertFalse(matchesWindowsArchive(file, DiscoveryPlatform.All))
        }
    }
}
