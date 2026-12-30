package zed.rainxch.feed.domain.repository

import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.feed.domain.model.FeedPage

interface FeedRepository {
    suspend fun getFeed(
        platform: DiscoveryPlatform,
        page: Int,
        forceRefresh: Boolean = false,
    ): Result<FeedPage>

    // Keeps these repos out of the feed for a while.
    suspend fun markShown(repoIds: List<Long>)
}
