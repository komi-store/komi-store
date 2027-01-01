package zed.rainxch.core.data.cache

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.dao.CacheDao
import zed.rainxch.core.data.local.db.entities.CacheEntryEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CacheManagerTest {
    @Test
    fun construction_does_not_resolve_the_cache_dao_until_a_real_read() =
        runBlocking {
            var providerCalls = 0
            val dao = FakeCacheDao()
            val cache =
                CacheManager(
                    cacheDaoProvider = {
                        providerCalls += 1
                        dao
                    },
                )

            assertEquals(0, providerCalls, "constructing CacheManager must stay lazy over the DAO")
            assertNull(cache.get<List<String>>("not-yet-cached"))
            assertEquals(1, providerCalls)
        }

    @Test
    fun a_row_that_cannot_be_read_is_a_miss_and_is_dropped() =
        runBlocking {
            val dao = FakeCacheDao(failReads = true)
            val cache = CacheManager(dao)

            assertNull(cache.get<List<String>>("details:releases:SagerNet/sing-box"))
            assertNull(cache.getStale<List<String>>("details:releases:SagerNet/sing-box"))
            assertNull(cache.getCachedAt("details:releases:SagerNet/sing-box"))
            assertEquals(List(3) { "details:releases:SagerNet/sing-box" }, dao.deleted)
        }

    @Test
    fun a_value_too_big_for_a_row_stays_in_memory_only() =
        runBlocking {
            val dao = FakeCacheDao()
            val cache = CacheManager(dao)
            val notes = "x".repeat(CacheManager.MAX_DISK_CHARS)

            cache.put("details:releases:big", listOf(notes), CacheManager.RELEASES)

            assertTrue(dao.rows.isEmpty())
            assertEquals(listOf("details:releases:big"), dao.deleted)
            assertEquals(listOf(notes), cache.get<List<String>>("details:releases:big"))
        }

    @Test
    fun a_normal_value_is_written_to_disk() =
        runBlocking {
            val dao = FakeCacheDao()
            val cache = CacheManager(dao)

            cache.put("details:releases:small", listOf("notes"), CacheManager.RELEASES)

            assertEquals(setOf("details:releases:small"), dao.rows.keys)
        }

    @Test
    fun memory_cache_is_lru_bounded_and_large_values_are_not_retained() =
        runBlocking {
            val dao = FakeCacheDao()
            val cache = CacheManager(dao)

            repeat(CacheManager.MAX_MEMORY_ENTRIES + 1) { index ->
                cache.put("k$index", listOf("v$index"), CacheManager.RELEASES)
            }
            assertEquals(CacheManager.MAX_MEMORY_ENTRIES, cache.memoryCache.size)
            assertFalse(cache.memoryCache.containsKey("k0"))
            assertTrue(cache.memoryCache.containsKey("k1"))

            cache.get<List<String>>("k1")
            cache.put("next", listOf("next"), CacheManager.RELEASES)
            assertTrue(cache.memoryCache.containsKey("k1"))
            assertFalse(cache.memoryCache.containsKey("k2"))

            val oversized = "x".repeat(CacheManager.MAX_MEMORY_SINGLE_CHARS + 1)
            cache.put("oversized", listOf(oversized), CacheManager.RELEASES)
            assertFalse(cache.memoryCache.containsKey("oversized"))
            assertFalse(dao.rows.containsKey("oversized"))
        }

    @Test
    fun a_database_read_that_races_clear_does_not_repopulate_the_memory_cache() =
        runBlocking {
            val dao = PausedReadCacheDao()
            val cache = CacheManager(dao)
            val row =
                CacheEntryEntity(
                    key = "k",
                    jsonData = "[\"value\"]",
                    cachedAt = 1L,
                    expiresAt = Long.MAX_VALUE,
                )
            dao.rows[row.key] = row

            val inFlight = async { cache.get<List<String>>("k") }
            dao.readStarted.await()
            cache.clearAll()
            dao.readMayFinish.complete(Unit)

            assertEquals(listOf("value"), inFlight.await())
            assertFalse(cache.memoryCache.containsKey("k"))
        }

    @Test
    fun a_late_disk_read_cannot_undo_a_refresh() =
        runBlocking {
            val cache = raceDiskRead { it.put("repo", "fresh", CacheManager.REPO_DETAILS) }
            assertEquals("fresh", cache.get<String>("repo"))
        }

    @Test
    fun a_late_disk_read_cannot_restore_an_invalidated_entry() =
        runBlocking {
            val cache = raceDiskRead { it.invalidate("repo") }
            assertNull(cache.get<String>("repo"))
        }

    @Test
    fun a_late_disk_read_cannot_repopulate_a_cleared_cache() =
        runBlocking {
            val cache = raceDiskRead { it.clearAll() }
            assertNull(cache.get<String>("repo"))
        }

    @Test
    fun a_failed_delete_and_cancelled_clear_still_evict_memory_entries() {
        runBlocking {
            val dao =
                object : CacheDao by FakeCacheDao() {
                    override suspend fun put(entry: CacheEntryEntity) = Unit

                    override suspend fun delete(key: String): Unit = error("disk unavailable")

                    override suspend fun deleteAll(): Unit = throw CancellationException()
                }
            val cache = CacheManager(dao)
            cache.put("repo", "old", CacheManager.REPO_DETAILS)
            assertFailsWith<IllegalStateException> { cache.invalidate("repo") }
            assertNull(cache.get<String>("repo"))
            cache.put("other", "old", CacheManager.REPO_DETAILS)
            assertFailsWith<CancellationException> { cache.clearAll() }
            assertNull(cache.get<String>("other"))
        }
    }

    @Test
    fun a_refresh_started_during_deletion_survives_in_memory_and_on_disk() =
        runBlocking {
            val resume = CompletableDeferred<Unit>()
            val backing = FakeCacheDao()
            val dao =
                object : CacheDao by backing {
                    override suspend fun delete(key: String) {
                        resume.await()
                        backing.delete(key)
                    }
                }
            val cache = CacheManager(dao)
            cache.put("repo", "old", CacheManager.REPO_DETAILS)
            val invalidation = async(start = CoroutineStart.UNDISPATCHED) { cache.invalidate("repo") }
            val refresh = async(start = CoroutineStart.UNDISPATCHED) { cache.put("repo", "new", CacheManager.REPO_DETAILS) }
            resume.complete(Unit)
            invalidation.await()
            refresh.await()
            assertEquals("new", cache.get<String>("repo"))
            assertEquals("new", CacheManager(dao).get<String>("repo"))
        }

    private suspend fun raceDiskRead(change: suspend (CacheManager) -> Unit): CacheManager =
        coroutineScope {
            val dao = FakeCacheDao()
            CacheManager(dao).put("repo", "old", CacheManager.REPO_DETAILS)
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val pausedDao =
                object : CacheDao by dao {
                    override suspend fun getValid(
                        key: String,
                        now: Long,
                    ): CacheEntryEntity? {
                        val row = dao.getValid(key, now)
                        started.complete(Unit)
                        resume.await()
                        return row
                    }
                }
            val cache = CacheManager(pausedDao)
            val loading = async { cache.get<String>("repo") }
            started.await()
            change(cache)
            resume.complete(Unit)
            loading.await()
            cache
        }

    private class FakeCacheDao(
        private val failReads: Boolean = false,
    ) : CacheDao {
        val rows = mutableMapOf<String, CacheEntryEntity>()
        val deleted = mutableListOf<String>()

        private fun read(key: String): CacheEntryEntity? {
            check(!failReads) { "Row too big to fit into CursorWindow" }
            return rows[key]
        }

        override suspend fun getValid(
            key: String,
            now: Long,
        ): CacheEntryEntity? = read(key)?.takeIf { it.expiresAt > now }

        override suspend fun getAny(key: String): CacheEntryEntity? = read(key)

        override suspend fun getValidByPrefix(
            prefix: String,
            now: Long,
        ): List<CacheEntryEntity> = rows.values.filter { it.key.startsWith(prefix) && it.expiresAt > now }

        override suspend fun put(entry: CacheEntryEntity) {
            rows[entry.key] = entry
        }

        override suspend fun delete(key: String) {
            deleted += key
            rows.remove(key)
        }

        override suspend fun deleteIfMatches(
            key: String,
            cachedAt: Long,
        ) {
            if (rows[key]?.cachedAt == cachedAt) rows.remove(key)
        }

        override suspend fun deleteByPrefix(prefix: String) {
            rows.keys.removeAll { it.startsWith(prefix) }
        }

        override suspend fun deleteExpired(now: Long) {
            rows.values.removeAll { it.expiresAt <= now }
        }

        override suspend fun deleteAll() {
            rows.clear()
        }
    }

    private class PausedReadCacheDao : CacheDao {
        val rows = mutableMapOf<String, CacheEntryEntity>()
        val readStarted = CompletableDeferred<Unit>()
        val readMayFinish = CompletableDeferred<Unit>()

        override suspend fun getValid(
            key: String,
            now: Long,
        ): CacheEntryEntity? {
            val row = rows[key]
            readStarted.complete(Unit)
            readMayFinish.await()
            return row
        }

        override suspend fun getAny(key: String): CacheEntryEntity? = rows[key]

        override suspend fun getValidByPrefix(
            prefix: String,
            now: Long,
        ): List<CacheEntryEntity> = emptyList()

        override suspend fun put(entry: CacheEntryEntity) {
            rows[entry.key] = entry
        }

        override suspend fun delete(key: String) {
            rows.remove(key)
        }

        override suspend fun deleteIfMatches(
            key: String,
            cachedAt: Long,
        ) {
            if (rows[key]?.cachedAt == cachedAt) rows.remove(key)
        }

        override suspend fun deleteByPrefix(prefix: String) {
            rows.keys.removeAll { it.startsWith(prefix) }
        }

        override suspend fun deleteExpired(now: Long) {
            rows.values.removeAll { it.expiresAt <= now }
        }

        override suspend fun deleteAll() {
            rows.clear()
        }
    }
}
