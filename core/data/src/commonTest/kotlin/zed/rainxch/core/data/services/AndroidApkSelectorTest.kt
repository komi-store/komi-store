package zed.rainxch.core.data.services

import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.system.SystemArchitecture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidApkSelectorTest {
    private fun apk(name: String) = GithubAsset(1L, name, "", 100L, "https://example.org/$name")

    @Test
    fun arm64_only_devices_cannot_fall_back_to_armv7() {
        val selector = AndroidApkSelector(listOf("arm64-v8a"))
        assertFalse(selector.isInstallable("app-armeabi-v7a.apk"))
        assertTrue(selector.isInstallable("app-arm64-v8a.apk"))
        assertTrue(selector.isInstallable("app-universal.apk"))
        assertNull(selector.choose(listOf(apk("app-armeabi-v7a.apk"))))
    }

    @Test
    fun x86_64_only_devices_cannot_fall_back_to_x86() {
        val selector = AndroidApkSelector(listOf("x86_64"))
        assertFalse(selector.isInstallable("app-x86.apk"))
        assertTrue(selector.isInstallable("app-x86_64.apk"))
        assertNull(selector.choose(listOf(apk("app-x86.apk"))))
    }

    @Test
    fun mixed_abi_devices_keep_their_fallback_but_prefer_native_builds() {
        val selector = AndroidApkSelector(listOf("arm64-v8a", "armeabi-v7a"))
        val fallback = apk("app-armeabi-v7a.apk")
        val native = apk("app-arm64-v8a.apk")
        assertTrue(selector.isInstallable(fallback.name))
        assertEquals(fallback, selector.choose(listOf(fallback)))
        assertEquals(native, selector.choose(listOf(fallback, native)))
        assertTrue(AndroidApkSelector(listOf("x86_64", "x86")).isInstallable("app-x86.apk"))
    }

    @Test
    fun an_empty_compatible_pool_does_not_reintroduce_rejected_files() {
        val selector = AndroidApkSelector(listOf("arm64-v8a"))
        assertNull(selector.choose(listOf(apk("app-x86_64.apk"), apk("app-linux-arm64.apk"), apk("app.zip"))))
    }

    @Test
    fun unknown_device_architecture_keeps_the_permissive_fallback() {
        val selector = AndroidApkSelector(emptyList())
        assertEquals(SystemArchitecture.UNKNOWN, selector.preferredArchitecture)
        assertTrue(selector.isInstallable("app-arm64-v8a.apk"))
        assertFalse(selector.isInstallable("app-linux-arm64.apk"))
    }
}
