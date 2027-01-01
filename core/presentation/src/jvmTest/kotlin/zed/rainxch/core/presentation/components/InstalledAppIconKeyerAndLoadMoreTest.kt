package zed.rainxch.core.presentation.components

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class InstalledAppIconKeyerAndLoadMoreTest {
    @Test
    fun cache_key_is_pure_and_invalidates_on_version_path_generation_or_size() {
        val base = InstalledAppIconRequest(packageName = "com.example.app", apkFilePath = null, versionStamp = 1L)
        val kBase = installedAppIconCacheKey(base, widthPx = 96, heightPx = 96, generation = 0L)
        val kSame = installedAppIconCacheKey(base, widthPx = 96, heightPx = 96, generation = 0L)
        val kVersionBump =
            installedAppIconCacheKey(base.copy(versionStamp = 2L), widthPx = 96, heightPx = 96, generation = 0L)
        val kPathChange =
            installedAppIconCacheKey(base.copy(apkFilePath = "/tmp/app.apk"), widthPx = 96, heightPx = 96, generation = 0L)
        val kGenBump = installedAppIconCacheKey(base, widthPx = 96, heightPx = 96, generation = 1L)
        val kResized = installedAppIconCacheKey(base, widthPx = 192, heightPx = 192, generation = 0L)

        assertEquals(kBase, kSame)
        assertNotEquals(kBase, kVersionBump)
        assertNotEquals(kBase, kPathChange)
        assertNotEquals(kBase, kGenBump)
        assertNotEquals(kBase, kResized)
    }

    @Test
    fun load_more_triggers_on_prefetch_and_empty_space_at_bottom_for_large_screens() {
        assertFalse(
            shouldTriggerLazyLoadMore(
                totalItemsCount = 0,
                lastVisibleIndex = null,
                lastVisibleBottomPx = null,
                viewportEndOffsetPx = 1000,
                prefetchCount = 4,
            ),
        )
        // First page does not fill a tall desktop viewport: must trigger page 2 immediately.
        assertTrue(
            shouldTriggerLazyLoadMore(
                totalItemsCount = 10,
                lastVisibleIndex = 9,
                lastVisibleBottomPx = 600,
                viewportEndOffsetPx = 1200,
                prefetchCount = 4,
                useFractionThreshold = true,
            ),
        )
        // Middle of a full list: must stay idle.
        assertFalse(
            shouldTriggerLazyLoadMore(
                totalItemsCount = 30,
                lastVisibleIndex = 10,
                lastVisibleBottomPx = 1250,
                viewportEndOffsetPx = 1200,
                prefetchCount = 4,
            ),
        )
        // Within prefetch window: must trigger.
        assertTrue(
            shouldTriggerLazyLoadMore(
                totalItemsCount = 30,
                lastVisibleIndex = 27,
                lastVisibleBottomPx = 1250,
                viewportEndOffsetPx = 1200,
                prefetchCount = 4,
            ),
        )
        // Error gating stays at callsite via enabled = ... && errorMessage == null (verified in integration).
    }
}
