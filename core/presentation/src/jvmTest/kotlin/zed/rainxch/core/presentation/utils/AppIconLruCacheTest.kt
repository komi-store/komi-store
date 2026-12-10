package zed.rainxch.core.presentation.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AppIconLruCacheTest {
    @Test
    fun evictsLeastRecentlyUsedByEntryCountAndByteBudget() {
        val cache =
            AppIconLruCache<AppIconCacheKey, ByteArray>(
                maxEntries = 3,
                maxBytes = 100L,
                sizeOf = { it.size.toLong() },
            )
        val k1 = AppIconCacheKey.Installed("com.demo.one", 10L, 64)
        val k2 = AppIconCacheKey.Installed("com.demo.two", 10L, 64)
        val k3 = AppIconCacheKey.Installed("com.demo.three", 10L, 64)
        val k4 = AppIconCacheKey.Installed("com.demo.four", 10L, 64)

        cache.put(k1, ByteArray(30))
        cache.put(k2, ByteArray(30))
        cache.put(k3, ByteArray(30))
        assertEquals(3, cache.size())
        assertEquals(90L, cache.currentBytes())

        // Touch k1 so k2 becomes least recently used.
        assertEquals(30, cache.get(k1)?.size)

        cache.put(k4, ByteArray(30))
        assertEquals(3, cache.size())
        assertEquals(90L, cache.currentBytes())
        assertNull(cache.get(k2))
        assertEquals(30, cache.get(k1)?.size)
        assertEquals(30, cache.get(k3)?.size)
        assertEquals(30, cache.get(k4)?.size)

        // Byte budget eviction: inserting 70 bytes keeps only the most recent <= 100 bytes.
        val kBig = AppIconCacheKey.Installed("com.demo.big", 10L, 128)
        cache.put(kBig, ByteArray(70))
        assertEquals(2, cache.size())
        assertEquals(100L, cache.currentBytes())
        assertNull(cache.get(k1))
        assertNull(cache.get(k3))
        assertEquals(30, cache.get(k4)?.size)
        assertEquals(70, cache.get(kBig)?.size)
    }

    @Test
    fun installedLastUpdateTimeAndApkMtimeSizeKeysInvalidateOnUpgrade() {
        val cache =
            AppIconLruCache<AppIconCacheKey, String>(
                maxEntries = 16,
                maxBytes = 1024L,
                sizeOf = { 16L },
            )
        val v1 = AppIconCacheKey.Installed("com.demo.app", lastUpdateTimeMs = 1_000L, targetPx = 96)
        val v2 = AppIconCacheKey.Installed("com.demo.app", lastUpdateTimeMs = 2_000L, targetPx = 96)
        val otherSize = AppIconCacheKey.Installed("com.demo.app", lastUpdateTimeMs = 1_000L, targetPx = 192)

        cache.put(v1, "icon-v1")
        assertEquals("icon-v1", cache.get(v1))
        assertNull(cache.get(v2))
        assertNull(cache.get(otherSize))

        val apkV1 = AppIconCacheKey.ApkFile("/tmp/app.apk", lastModifiedMs = 500L, fileSizeBytes = 10_000L, targetPx = 96)
        val apkModified = AppIconCacheKey.ApkFile("/tmp/app.apk", lastModifiedMs = 600L, fileSizeBytes = 10_000L, targetPx = 96)
        val apkResized = AppIconCacheKey.ApkFile("/tmp/app.apk", lastModifiedMs = 500L, fileSizeBytes = 12_000L, targetPx = 96)

        cache.put(apkV1, "apk-v1")
        assertEquals("apk-v1", cache.get(apkV1))
        assertNull(cache.get(apkModified))
        assertNull(cache.get(apkResized))
    }
}
