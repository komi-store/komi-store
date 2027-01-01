package zed.rainxch.core.data.services

import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.model.system.SystemArchitecture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopInstallerTest {
    private val installer = DesktopInstaller(Platform.MACOS, DesktopInstallerInfoExtractor())

    private fun asset(name: String) = GithubAsset(1L, name, "application/octet-stream", 100L, "https://example.org/$name")

    @Test
    fun darwin_names_do_not_override_a_conflicting_cpu() {
        val foreign =
            when (installer.detectSystemArchitecture()) {
                SystemArchitecture.X86_64, SystemArchitecture.X86 -> "arm64"
                SystemArchitecture.AARCH64, SystemArchitecture.ARM, SystemArchitecture.UNKNOWN -> return
            }
        val wrong = asset("App-darwin-$foreign.dmg")
        val portable = asset("App-universal.pkg")
        assertFalse(installer.isAssetInstallable(wrong.name))
        assertFalse(installer.isAssetInstallable("App-$foreign.pkg"))
        assertFalse(installer.isAssetInstallable("UniversalMediaServer-darwin-$foreign.dmg"))
        assertEquals(portable, installer.choosePrimaryAsset(listOf(wrong, portable)))
        assertNull(installer.choosePrimaryAsset(listOf(wrong)))
    }

    @Test
    fun an_apple_silicon_mac_takes_an_intel_build_only_without_a_native_one() {
        if (installer.detectSystemArchitecture() != SystemArchitecture.AARCH64) return
        val intel = asset("App-darwin-x64.dmg")
        val native = asset("App-darwin-arm64.pkg")
        assertTrue(installer.isAssetInstallable(intel.name))
        assertEquals(native, installer.choosePrimaryAsset(listOf(intel, native)))
        assertEquals(intel, installer.choosePrimaryAsset(listOf(intel)))
    }

    @Test
    fun unlabelled_and_universal_mac_installers_remain_available() {
        assertTrue(installer.isAssetInstallable("App-darwin.dmg"))
        assertTrue(installer.isAssetInstallable("App-universal.pkg"))
        assertTrue(installer.isAssetInstallable("App-darwin-arm64-x86_64.dmg"))
        assertTrue(installer.isAssetInstallable("App-1.0.386.dmg"))
        assertTrue(installer.isAssetInstallable("App-universal2-x64.pkg"))
        assertTrue(installer.isAssetInstallable("App.dmg"))
        assertFalse(installer.isAssetInstallable("App-darwin.dmg.sha256"))
    }
}
