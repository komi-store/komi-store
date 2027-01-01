package zed.rainxch.details.data.repository

import kotlinx.coroutines.CancellationException
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.cache.CacheManager.CacheTtl.RELEASES
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.mappers.toDomain
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.error.RateLimitException

internal suspend fun CacheManager.loadForgejoReleases(
    cacheKey: String,
    bypassCache: Boolean,
    allowStale: Boolean,
    processBody: (String) -> String,
    request: suspend () -> Result<List<ReleaseNetwork>>,
): List<GithubRelease> {
    val cached = if (bypassCache) null else get<List<GithubRelease>>(cacheKey)
    if (!cached.isNullOrEmpty()) return cached
    val response =
        try {
            request()
        } catch (e: RateLimitException) {
            Result.failure(e)
        }
    return response
        .mapCatching { releases ->
            releases
                .filter { it.draft != true }
                .map { it.copy(body = it.body?.let(processBody)).toDomain() }
                .sortedByDescending { it.publishedAt }
        }.fold(
            onSuccess = { result ->
                if (result.isNotEmpty()) {
                    put(cacheKey, result, RELEASES)
                } else if (bypassCache) {
                    invalidate(cacheKey)
                }
                result
            },
            onFailure = { error ->
                if (!allowStale || error !is Exception || error is CancellationException) throw error
                getStale<List<GithubRelease>>(cacheKey) ?: throw error
            },
        )
}
