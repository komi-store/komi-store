package zed.rainxch.search.data.utils

import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowsArchiveTest {
    @Test
    fun zip_and_msix_files_are_worth_asking_about_for_windows_and_all() {
        for (name in listOf("ropy-x86_64-pc-windows-msvc.zip", "App-x64.ZIP", "App_1.0_x64.msix", "App.msixbundle")) {
            val assetNames = listOf("checksums.txt", name)
            assertTrue(mayHoldWindowsApp(assetNames, DiscoveryPlatform.Windows))
            assertTrue(mayHoldWindowsApp(assetNames, DiscoveryPlatform.All))
            assertFalse(mayHoldWindowsApp(assetNames, DiscoveryPlatform.Android))
            assertFalse(mayHoldWindowsApp(assetNames, DiscoveryPlatform.Macos))
            assertFalse(mayHoldWindowsApp(assetNames, DiscoveryPlatform.Linux))
        }
    }

    @Test
    fun other_files_are_not() {
        for (name in listOf("app.tar.gz", "app-windows.7z", "app-windows.zip.sha256", "app.apk")) {
            assertFalse(mayHoldWindowsApp(listOf(name), DiscoveryPlatform.Windows))
        }
    }
}
