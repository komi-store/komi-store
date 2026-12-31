package zed.rainxch.core.domain.utils

import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AssetPlatformTest {
    @Test
    fun alpine_nfpm_apks_are_not_android() {
        assertFalse(isAndroidApk("task_3.51.1_linux_arm64.apk"))
        assertFalse(isAndroidApk("task_3.51.1_linux_386.apk"))
        assertFalse(isAndroidApk("task_3.51.1_linux_amd64.apk"))
        assertFalse(isAndroidApk("k8sgpt_amd64.apk"))
        assertFalse(isAndroidApk("spicedb_1.54.0_linux_arm64.apk"))
    }

    @Test
    fun genuine_android_apks_are_android() {
        assertTrue(isAndroidApk("app-arm64-v8a-release.apk"))
        assertTrue(isAndroidApk("app-armeabi-v7a-release.apk"))
        assertTrue(isAndroidApk("v2rayNG_2.2.5_universal.apk"))
        assertTrue(isAndroidApk("v2rayNG_2.2.5_x86_64.apk"))
        assertTrue(isAndroidApk("v2rayNG_2.2.5_x86.apk"))
        assertTrue(isAndroidApk("Magisk-v30.7.apk"))
        assertTrue(isAndroidApk("app-release.apk"))
    }

    @Test
    fun linux_only_arch_apks_are_not_android() {
        assertFalse(isAndroidApk("tool_armhf.apk"))
        assertFalse(isAndroidApk("tool_armv7l.apk"))
        assertFalse(isAndroidApk("tool_arm32.apk"))
        assertFalse(isAndroidApk("tool_riscv64.apk"))
        assertFalse(isAndroidApk("tool_s390x.apk"))
        assertFalse(isAndroidApk("tool_ppc64le.apk"))
    }

    @Test
    fun non_apk_is_not_android_apk() {
        assertFalse(isAndroidApk("tool_linux_amd64.deb"))
        assertFalse(isAndroidApk("tool.AppImage"))
    }

    @Test
    fun alpine_apk_groups_under_linux_not_android() {
        assertEquals(DiscoveryPlatform.Linux, assetPlatformOf("task_3.51.1_linux_arm64.apk"))
        assertEquals(DiscoveryPlatform.Linux, assetPlatformOf("sunshine-alpine-aarch64.apk"))
        assertEquals(DiscoveryPlatform.Linux, assetPlatformOf("sunshine-alpine-x86_64.apk"))
        assertEquals(DiscoveryPlatform.Android, assetPlatformOf("app-arm64-v8a-release.apk"))
        assertEquals(DiscoveryPlatform.Android, assetPlatformOf("v2rayNG_2.2.5_universal.apk"))
    }

    @Test
    fun windows_packages_exclude_signatures_and_checksums() {
        for (name in listOf("app.msix", "App.MSIXBUNDLE", "setup.msi", "setup.exe")) {
            assertEquals(DiscoveryPlatform.Windows, assetPlatformOf(name))
            assertFalse(isArchiveAsset(name))
        }
        assertFalse(isWindowsInstaller("app.msix.sha256"))
        assertFalse(isWindowsInstaller("app.msixbundle.sig"))
        assertFalse(isWindowsInstaller("app.msixupload"))
    }

    @Test
    fun source_rpms_are_not_linux_installers() {
        for (name in listOf("app-1.2-1.src.rpm", "app-1.2-1.NOSRC.RPM", "app.x86_64.rpm.asc")) {
            assertNull(assetPlatformOf(name), name)
        }
        for (name in listOf("app-1.2-1.noarch.rpm", "app-1.2-1.X86_64.RPM", "app.src-1.2.rpm")) {
            assertEquals(DiscoveryPlatform.Linux, assetPlatformOf(name), name)
        }
    }

    @Test
    fun archives_are_detected_by_name() {
        assertTrue(isArchiveAsset("komi-store-1.0.0.zip"))
        assertTrue(isArchiveAsset("komi-store-1.0.0.ZIP"))
        assertTrue(isArchiveAsset("komi-store-1.0.0.7z"))
        assertTrue(isArchiveAsset("komi-store-1.0.0.tar.gz"))
        assertTrue(isArchiveAsset("komi-store-1.0.0.tar.xz"))
        assertTrue(isArchiveAsset("komi-store-1.0.0.tar.zst"))
        assertTrue(isArchiveAsset("komi-store-1.0.0.tgz"))
    }

    @Test
    fun installers_are_never_archives() {
        assertFalse(isArchiveAsset("komi-store-1.0.0.apk"))
        assertFalse(isArchiveAsset("komi-store-1.0.0.exe"))
        assertFalse(isArchiveAsset("komi-store-1.0.0-1-x86_64.pkg.tar.zst"))
        assertFalse(isArchiveAsset("checksums.txt"))
    }

    @Test
    fun alpine_tagged_apks_are_not_android() {
        assertFalse(isAndroidApk("sunshine-alpine-aarch64.apk"))
        assertFalse(isAndroidApk("sunshine-alpine-x86_64.apk"))
        assertFalse(isAndroidApk("tool_alpine_3.20_aarch64.apk"))
        assertFalse(isAndroidApk("sunshine_2026.914.233613_alpine3.24_aarch64.apk"))
        assertFalse(isAndroidApk("wezterm-alpine3.15-20230408.112425-r0.apk"))
    }

    @Test
    fun android_apps_named_alpine_stay_android() {
        assertTrue(isAndroidApk("alpine-term.apk"))
        assertTrue(isAndroidApk("alpine-term-qemu64.apk"))
        assertTrue(isAndroidApk("alpine_3.2.1.apk"))
    }
}
