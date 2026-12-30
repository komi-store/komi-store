package zed.rainxch.details.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.local.db.dao.CacheDao
import zed.rainxch.core.data.local.db.entities.CacheEntryEntity
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ForgejoReleasesTest {
    private val cache = CacheManager(ReleaseCacheDao())
    private val key = "details:releases:forgejo:v2:codeberg.org:team/app"

    private fun release(id: Long) =
        ReleaseNetwork(
            id = id,
            tagName = "v$id",
            htmlUrl = "https://codeberg.org/team/app/releases/tag/v$id",
            assets = emptyList(),
        )

    private suspend fun read(
        refresh: Boolean = false,
        allowStale: Boolean = !refresh,
        request: suspend () -> Result<List<ReleaseNetwork>>,
    ) = cache.loadForgejoReleases(key, refresh, allowStale, { it }, request)

    @Test
    fun manual_refresh_replaces_a_warm_cache_and_normal_reads_reuse_it() =
        runBlocking {
            read { Result.success(listOf(release(1))) }
            val fresh = read(refresh = true) { Result.success(listOf(release(2))) }
            assertEquals("v2", fresh.single().tagName)
            assertEquals(fresh, read { error("unexpected request") })
        }

    @Test
    fun a_failed_refresh_reports_failure_without_removing_the_previous_releases() =
        runBlocking {
            val previous = read { Result.success(listOf(release(1))) }
            assertFailsWith<IllegalStateException> {
                read(refresh = true) { Result.failure(IllegalStateException("offline")) }
            }
            assertEquals(previous, read { error("unexpected request") })
        }

    @Test
    fun a_failure_without_a_stored_copy_is_not_an_empty_release_list() {
        runBlocking {
            assertFailsWith<IllegalStateException> {
                read { Result.failure(IllegalStateException("offline")) }
            }
        }
    }

    @Test
    fun stale_fallback_requires_permission_and_never_swallows_cancellation() {
        runBlocking {
            val previous = read { Result.success(listOf(release(1))) }
            val fallback = read(refresh = true, allowStale = true) { Result.failure(IllegalStateException("offline")) }
            assertEquals(previous, fallback)
            assertFailsWith<CancellationException> {
                read(refresh = true, allowStale = true) { Result.failure(CancellationException()) }
            }
        }
    }

    @Test
    fun a_rate_limit_thrown_by_the_client_also_respects_the_stale_policy() {
        runBlocking {
            val previous = read { Result.success(listOf(release(1))) }
            val limited = RateLimitException(RateLimitInfo(limit = 60, remaining = 0, resetTimestamp = 0))
            assertEquals(previous, read(refresh = true, allowStale = true) { throw limited })
            assertFailsWith<RateLimitException> { read(refresh = true) { throw limited } }
        }
    }

    @Test
    fun a_successful_refresh_with_no_published_release_does_not_revive_a_removed_release() =
        runBlocking {
            read { Result.success(listOf(release(1))) }
            assertTrue(read(refresh = true) { Result.success(listOf(release(2).copy(draft = true))) }.isEmpty())
            assertTrue(read { Result.success(emptyList()) }.isEmpty())
        }

    private class ReleaseCacheDao : CacheDao {
        private val entries = mutableMapOf<String, CacheEntryEntity>()

        override suspend fun getValid(
            key: String,
            now: Long,
        ) = entries[key]?.takeIf { it.expiresAt > now }

        override suspend fun getAny(key: String) = entries[key]

        override suspend fun put(entry: CacheEntryEntity) {
            entries[entry.key] = entry
        }

        override suspend fun delete(key: String) {
            entries.remove(key)
        }

        override suspend fun getValidByPrefix(
            prefix: String,
            now: Long,
        ): List<CacheEntryEntity> = error("unexpected prefix read")

        override suspend fun deleteIfMatches(
            key: String,
            cachedAt: Long,
        ): Unit = error("unexpected decode failure")

        override suspend fun deleteByPrefix(prefix: String): Unit = error("unexpected prefix deletion")

        override suspend fun deleteExpired(now: Long): Unit = error("unexpected cleanup")

        override suspend fun deleteAll(): Unit = error("unexpected clear")
    }
}
