package zed.rainxch.feed.data.data_source

import zed.rainxch.core.data.local.db.dao.CacheDao
import zed.rainxch.core.data.local.db.entities.CacheEntryEntity

internal class FakeCacheDao : CacheDao {
    private val rows = mutableMapOf<String, CacheEntryEntity>()

    override suspend fun getValid(
        key: String,
        now: Long,
    ): CacheEntryEntity? = rows[key]?.takeIf { it.expiresAt > now }

    override suspend fun getAny(key: String): CacheEntryEntity? = rows[key]

    override suspend fun getValidByPrefix(
        prefix: String,
        now: Long,
    ): List<CacheEntryEntity> = rows.values.filter { it.key.startsWith(prefix) && it.expiresAt > now }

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
