package zed.rainxch.feed.data.data_source

import kotlinx.coroutines.flow.first
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.HiddenReposRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.SeenReposRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.feed.domain.model.FeedTaste
import zed.rainxch.feed.domain.util.FeedTasteReader

class FeedTasteSource(
    private val installedAppsRepository: InstalledAppsRepository,
    private val favouritesRepository: FavouritesRepository,
    private val starredRepository: StarredRepository,
    private val seenReposRepository: SeenReposRepository,
    private val hiddenReposRepository: HiddenReposRepository,
) {
    suspend fun load(): FeedTaste =
        FeedTasteReader.read(
            installed = installedAppsRepository.getAllInstalledApps().first(),
            favourites = favouritesRepository.getAllFavorites().first(),
            starred = starredRepository.getAllStarred().first(),
            seen = seenReposRepository.getAllSeenRepos().first(),
            hiddenIds = hiddenReposRepository.getAllHiddenRepoIds().first(),
        )
}
