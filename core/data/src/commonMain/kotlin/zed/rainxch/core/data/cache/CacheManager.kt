package zed.rainxch.core.data.cache

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import zed.rainxch.core.data.local.db.dao.CacheDao
import zed.rainxch.core.data.local.db.entities.CacheEntryEntity
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

class CacheManager(
    cacheDaoProvider: () -> CacheDao,
    appScope: CoroutineScope? = null,
) {
    constructor(
        cacheDao: CacheDao,
        appScope: CoroutineScope? = null,
    ) : this(cacheDaoProvider = { cacheDao }, appScope = appScope)

    @PublishedApi
    internal val cacheDao: CacheDao by lazy(cacheDaoProvider)

    @PublishedApi
    internal val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

    @PublishedApi
    internal val memoryCache = LinkedHashMap<String, Pair<Long, String>>(16, 0.75f, true)

    @PublishedApi
    internal val memoryCacheMutex = Mutex()

    @PublishedApi
    internal var invalidationEpoch: Long = 0L

    init {
        appScope?.launch {
            while (true) {
                delay(CLEANUP_INTERVAL_MS)
                val _ = runCatching { cleanupExpired() }
            }
        }
    }

    fun now(): Long = Clock.System.now().toEpochMilliseconds()

    suspend inline fun <reified T> get(key: String): T? {
        val currentTime = now()

        val readEpoch: Long
        val cached =
            memoryCacheMutex.withLock {
                readEpoch = invalidationEpoch
                memoryCache[key]
            }
        if (cached != null) {
            val (expiresAt, jsonData) = cached
            if (expiresAt > currentTime) {
                return try {
                    json.decodeFromString(serializer<T>(), jsonData)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    memoryCacheMutex.withLock {
                        if (memoryCache[key] == cached) memoryCache.remove(key)
                    }
                    null
                }
            } else {
                memoryCacheMutex.withLock {
                    if (memoryCache[key] == cached) memoryCache.remove(key)
                }
            }
        }

        val entry = readRow(key) { cacheDao.getValid(key, currentTime) } ?: return null
        val snapshot = entry.expiresAt to entry.jsonData
        memoryCacheMutex.withLock {
            // A refresh, invalidation or sign-out can finish while the DAO read is suspended.
            if (readEpoch == invalidationEpoch && key !in memoryCache) {
                putMemoryLocked(key, snapshot)
            }
        }

        return try {
            json.decodeFromString(serializer<T>(), entry.jsonData)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            cacheDao.deleteIfMatches(key, entry.cachedAt)
            memoryCacheMutex.withLock {
                if (memoryCache[key] == snapshot) memoryCache.remove(key)
            }
            null
        }
    }

    suspend inline fun <reified T> getStale(key: String): T? {
        val entry = readRow(key) { cacheDao.getAny(key) } ?: return null
        return try {
            json.decodeFromString(serializer<T>(), entry.jsonData)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend inline fun <reified T> put(
        key: String,
        value: T,
        ttlMillis: Long,
    ) {
        val currentTime = now()
        val jsonData = json.encodeToString(serializer<T>(), value)
        val expiresAt = currentTime + ttlMillis

        memoryCacheMutex.withLock {
            invalidationEpoch += 1L
            putMemoryLocked(key, expiresAt to jsonData)
            if (jsonData.length > MAX_DISK_CHARS) {
                cacheDao.delete(key)
                return
            }

            cacheDao.put(
                CacheEntryEntity(
                    key = key,
                    jsonData = jsonData,
                    cachedAt = currentTime,
                    expiresAt = expiresAt,
                ),
            )
        }
    }

    suspend fun getCachedAt(key: String): Long? = readRow(key) { cacheDao.getValid(key, now()) }?.cachedAt

    // Android reads a row through a 2 MB CursorWindow and throws SQLiteBlobTooBigException
    // for a bigger one (sing-box's release list), so a row that can't be read is a miss.
    @PublishedApi
    internal suspend fun readRow(
        key: String,
        read: suspend () -> CacheEntryEntity?,
    ): CacheEntryEntity? =
        try {
            read()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            cacheDao.delete(key)
            null
        }

    suspend fun invalidate(key: String) {
        memoryCacheMutex.withLock {
            invalidationEpoch += 1L
            memoryCache.remove(key)
            cacheDao.delete(key)
        }
    }

    suspend fun clearAll() {
        memoryCacheMutex.withLock {
            invalidationEpoch += 1L
            memoryCache.clear()
            cacheDao.deleteAll()
        }
    }

    suspend fun cleanupExpired() {
        val currentTime = now()
        memoryCacheMutex.withLock {
            val expiredKeys =
                memoryCache.entries
                    .filter { it.value.first <= currentTime }
                    .map { it.key }
            expiredKeys.forEach { memoryCache.remove(it) }
        }
        cacheDao.deleteExpired(currentTime)
    }

    @PublishedApi
    internal fun putMemoryLocked(
        key: String,
        snapshot: Pair<Long, String>,
    ) {
        if (snapshot.second.length > MAX_MEMORY_SINGLE_CHARS) {
            memoryCache.remove(key)
            return
        }
        memoryCache[key] = snapshot
        while (
            memoryCache.size > MAX_MEMORY_ENTRIES ||
            memoryCache.values.sumOf { it.second.length } > MAX_MEMORY_TOTAL_CHARS
        ) {
            val eldest = memoryCache.keys.firstOrNull() ?: break
            memoryCache.remove(eldest)
        }
    }

    companion object CacheTtl {
        val HOME_REPOS = 24.hours.inWholeMilliseconds
        val FEED = 3.hours.inWholeMilliseconds
        val REPO_DETAILS = 6.hours.inWholeMilliseconds
        val RELEASES = 6.hours.inWholeMilliseconds
        val README = 12.hours.inWholeMilliseconds
        val USER_PROFILE = 6.hours.inWholeMilliseconds
        val SEARCH_RESULTS = 1.hours.inWholeMilliseconds
        val REPO_STATS = 6.hours.inWholeMilliseconds
        const val CLEANUP_INTERVAL_MS: Long = 60L * 60L * 1000L

        // Up to 3 UTF-8 bytes a char keeps a row under the 2 MB CursorWindow; bigger values stay in memory.
        const val MAX_DISK_CHARS = 600_000
        const val MAX_MEMORY_ENTRIES = 64
        const val MAX_MEMORY_TOTAL_CHARS = 4_000_000
        const val MAX_MEMORY_SINGLE_CHARS = 1_500_000
    }
}
