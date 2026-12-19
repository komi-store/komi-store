package zed.rainxch.core.presentation.utils

sealed interface AppIconCacheKey {
    val targetPx: Int

    data class Installed(
        val packageName: String,
        val lastUpdateTimeMs: Long,
        override val targetPx: Int,
    ) : AppIconCacheKey

    data class ApkFile(
        val apkFilePath: String,
        val lastModifiedMs: Long,
        val fileSizeBytes: Long,
        override val targetPx: Int,
    ) : AppIconCacheKey
}

const val DEFAULT_ICON_CACHE_MAX_ENTRIES = 128
const val DEFAULT_ICON_CACHE_MAX_BYTES = 16L * 1024L * 1024L

class AppIconLruCache<K, V>(
    private val maxEntries: Int = DEFAULT_ICON_CACHE_MAX_ENTRIES,
    private val maxBytes: Long = DEFAULT_ICON_CACHE_MAX_BYTES,
    private val sizeOf: (V) -> Long,
) {
    private data class Entry<V>(
        val value: V,
        val bytes: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<K, Entry<V>>()
    private var totalBytes: Long = 0L

    fun get(key: K): V? =
        synchronized(lock) {
            val existing = entries.remove(key) ?: return@synchronized null
            entries[key] = existing
            existing.value
        }

    fun put(
        key: K,
        value: V,
    ) {
        val itemBytes = sizeOf(value).coerceAtLeast(1L)
        synchronized(lock) {
            entries.remove(key)?.let { removed ->
                totalBytes -= removed.bytes
            }
            if (maxEntries <= 0 || itemBytes > maxBytes) {
                return
            }
            entries[key] = Entry(value = value, bytes = itemBytes)
            totalBytes += itemBytes
            evictIfNeededLocked()
        }
    }

    fun remove(key: K): V? =
        synchronized(lock) {
            val removed = entries.remove(key) ?: return@synchronized null
            totalBytes -= removed.bytes
            removed.value
        }

    fun removeIf(predicate: (K) -> Boolean): Int =
        synchronized(lock) {
            val iterator = entries.entries.iterator()
            var removedCount = 0
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (predicate(entry.key)) {
                    totalBytes -= entry.value.bytes
                    iterator.remove()
                    removedCount++
                }
            }
            removedCount
        }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            totalBytes = 0L
        }
    }

    fun size(): Int = synchronized(lock) { entries.size }

    fun currentBytes(): Long = synchronized(lock) { totalBytes }

    private fun evictIfNeededLocked() {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext() && (entries.size > maxEntries || totalBytes > maxBytes)) {
            val eldest = iterator.next()
            totalBytes -= eldest.value.bytes
            iterator.remove()
        }
    }
}
