package zed.rainxch.feed.domain.util

import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.isReallyInstalled
import zed.rainxch.core.domain.model.repository.FavoriteRepo
import zed.rainxch.core.domain.model.repository.SeenRepo
import zed.rainxch.core.domain.model.repository.StarredRepository
import zed.rainxch.feed.domain.model.FeedInterest
import zed.rainxch.feed.domain.model.FeedTaste

object FeedTasteReader {
    fun read(
        installed: List<InstalledApp>,
        favourites: List<FavoriteRepo>,
        starred: List<StarredRepository>,
        seen: List<SeenRepo>,
        hiddenIds: Set<Long>,
    ): FeedTaste {
        val recentlyStarred = starred.sortedByDescending { it.starredAt ?: it.addedAt }.take(MAX_STARRED)
        val recentlyOpened = seen.sortedByDescending { it.seenAt }.take(MAX_OPENED)
        val interests =
            installed.filter { it.isReallyInstalled() }.map { FeedInterest(it.repoId, it.repoName, it.repoDescription) } +
                favourites.map { FeedInterest(it.repoId, it.repoName, it.repoDescription) } +
                recentlyStarred.map { FeedInterest(it.repoId, it.repoName, it.repoDescription) } +
                recentlyOpened.map { FeedInterest(it.repoId, it.repoName, it.repoDescription, weight = OPENED_WEIGHT) }

        val excludedIds = hiddenIds + KOMI_STORE_REPO_ID
        return FeedTaste(
            interests = interests.filter { it.repoId !in excludedIds }.distinctBy { it.repoId },
            knownIds =
                buildSet {
                    addAll(excludedIds)
                    installed.mapTo(this) { it.repoId }
                    favourites.mapTo(this) { it.repoId }
                    starred.mapTo(this) { it.repoId }
                    seen.mapTo(this) { it.repoId }
                },
        )
    }

    // Komi Store lists itself as an installed app, which says nothing about the person.
    private const val KOMI_STORE_REPO_ID = 1101281251L

    private const val MAX_STARRED = 100
    private const val MAX_OPENED = 20
    private const val OPENED_WEIGHT = 0.5
}
