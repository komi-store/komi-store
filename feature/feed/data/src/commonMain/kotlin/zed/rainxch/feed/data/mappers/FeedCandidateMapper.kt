package zed.rainxch.feed.data.mappers

import zed.rainxch.core.data.dto.BackendFeedCandidate
import zed.rainxch.core.data.mappers.toSummary
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.feed.domain.model.FeedCandidate

fun BackendFeedCandidate.toDomain(platform: DiscoveryPlatform): FeedCandidate =
    FeedCandidate(
        repo = repo.toSummary(platform),
        quality = quality,
        rising = rising,
        fresh = fresh,
    )
