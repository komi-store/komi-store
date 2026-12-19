package zed.rainxch.core.presentation.components

import androidx.compose.ui.graphics.ImageBitmap
import zed.rainxch.core.presentation.utils.AppIconCacheKey
import zed.rainxch.core.presentation.utils.AppIconLruCache
import zed.rainxch.core.presentation.utils.DEFAULT_ICON_CACHE_MAX_BYTES
import zed.rainxch.core.presentation.utils.DEFAULT_ICON_CACHE_MAX_ENTRIES

internal object AndroidAppIconCache {
    private const val BYTES_PER_PIXEL = 4L

    private sealed interface SourceSlot {
        data class Installed(
            val packageName: String,
            val targetPx: Int,
        ) : SourceSlot

        data class ApkFile(
            val apkFilePath: String,
            val targetPx: Int,
        ) : SourceSlot
    }

    private val indexLock = Any()
    private val latestKeyBySlot = mutableMapOf<SourceSlot, AppIconCacheKey>()

    private val lru =
        AppIconLruCache<AppIconCacheKey, ImageBitmap>(
            maxEntries = DEFAULT_ICON_CACHE_MAX_ENTRIES,
            maxBytes = DEFAULT_ICON_CACHE_MAX_BYTES,
            sizeOf = { bitmap -> bitmap.width.toLong() * bitmap.height.toLong() * BYTES_PER_PIXEL },
        )

    // O(1) main-thread memory lookup without PackageManager IPC or filesystem stat.
    fun peekSync(
        packageName: String,
        apkFilePath: String?,
        targetPx: Int,
    ): ImageBitmap? {
        val installedKey =
            synchronized(indexLock) {
                latestKeyBySlot[SourceSlot.Installed(packageName, targetPx)]
            }
        val installedHit = installedKey?.let { lru.get(it) }
        val apkHit =
            if (installedHit == null && apkFilePath != null) {
                val apkKey =
                    synchronized(indexLock) {
                        latestKeyBySlot[SourceSlot.ApkFile(apkFilePath, targetPx)]
                    }
                apkKey?.let { lru.get(it) }
            } else {
                null
            }
        return installedHit ?: apkHit
    }

    fun get(key: AppIconCacheKey): ImageBitmap? = lru.get(key)

    fun put(
        key: AppIconCacheKey,
        bitmap: ImageBitmap,
    ) {
        val slot = slotOf(key)
        val previous =
            synchronized(indexLock) {
                latestKeyBySlot.put(slot, key)
            }
        if (previous != null && previous != key) {
            lru.remove(previous)
        }
        lru.put(key, bitmap)
    }

    fun invalidateInstalled(
        packageName: String,
        targetPx: Int,
    ) {
        val previous =
            synchronized(indexLock) {
                latestKeyBySlot.remove(SourceSlot.Installed(packageName, targetPx))
            }
        if (previous != null) {
            lru.remove(previous)
        }
    }

    fun invalidateApk(
        apkFilePath: String,
        targetPx: Int,
    ) {
        val previous =
            synchronized(indexLock) {
                latestKeyBySlot.remove(SourceSlot.ApkFile(apkFilePath, targetPx))
            }
        if (previous != null) {
            lru.remove(previous)
        }
    }

    private fun slotOf(key: AppIconCacheKey): SourceSlot =
        when (key) {
            is AppIconCacheKey.Installed -> SourceSlot.Installed(key.packageName, key.targetPx)
            is AppIconCacheKey.ApkFile -> SourceSlot.ApkFile(key.apkFilePath, key.targetPx)
        }
}
