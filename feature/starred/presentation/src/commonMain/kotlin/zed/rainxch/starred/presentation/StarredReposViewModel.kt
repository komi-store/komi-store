@file:OptIn(ExperimentalTime::class)

package zed.rainxch.starred.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import zed.rainxch.core.domain.model.repository.FavoriteRepo
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.presentation.utils.toUserMessage
import zed.rainxch.githubstore.core.presentation.res.*
import zed.rainxch.starred.presentation.mappers.toStarredRepositoryUi
import zed.rainxch.starred.presentation.model.StarredRepositoryUi
import zed.rainxch.starred.presentation.model.StarredSortRule
import zed.rainxch.starred.presentation.res.starred_load_more_failed
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import zed.rainxch.starred.presentation.res.Res as StarredRes

@Suppress("TooManyFunctions")
class StarredReposViewModel(
    private val userSessionRepository: UserSessionRepository,
    private val starredRepository: StarredRepository,
    private val favouritesRepository: FavouritesRepository,
    private val tweaksRepository: TweaksRepository,
) : ViewModel() {
    private companion object {
        const val STARRED_PAGE_SIZE = 50
    }

    private var hasLoadedInitialData = false
    val sceneTicket: SceneTicket = SceneTicket(SceneSlot.StackScreen, "starred:${hashCode()}")
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private var hasLoadedPageMetadata = false
    private var syncJob: Job? = null
    private var loadMoreJob: Job? = null

    private val _state = MutableStateFlow(StarredReposState())
    val state = _state.asStateFlow()

    init {
        if (!hasLoadedInitialData) {
            checkAuthAndLoad()
            hasLoadedInitialData = true
        }
    }

    private fun updateState(transform: (StarredReposState) -> StarredReposState) {
        _state.update { current ->
            val updated = transform(current)
            val matching = filterStarred(updated.starredRepositories, updated.searchQuery).distinctBy { it.repoId }
            val installable = matching.filter { it.latestRelease != null }
            updated.copy(
                filteredRepositories = if (updated.showAllStarred) matching.toImmutableList() else installable.toImmutableList(),
                notInstallableCount = matching.size - installable.size,
            )
        }
    }

    private fun filterStarred(
        repositories: ImmutableList<StarredRepositoryUi>,
        query: String,
    ): List<StarredRepositoryUi> {
        val normalized = query.trim().lowercase()
        if (normalized.isBlank()) return repositories

        return repositories.filter { repository ->
            repository.repoName.lowercase().contains(normalized) ||
                repository.repoOwner.lowercase().contains(normalized) ||
                repository.repoDescription?.lowercase()?.contains(normalized) == true ||
                repository.primaryLanguage?.lowercase()?.contains(normalized) == true
        }
    }

    private suspend fun lastSyncSubtitle(lastSyncTime: Long?): String? {
        if (lastSyncTime == null) return null

        val diff = Clock.System.now().toEpochMilliseconds() - lastSyncTime
        val relative =
            when {
                diff < 60_000 -> getString(Res.string.just_now)
                diff < 3_600_000 -> getString(Res.string.minutes_ago, diff / 60_000)
                diff < 86_400_000 -> getString(Res.string.hours_ago, diff / 3_600_000)
                else -> getString(Res.string.days_ago, diff / 86_400_000)
            }

        return "${getString(Res.string.last_synced)}: $relative"
    }

    private fun checkAuthAndLoad() {
        sceneScope.launch {
            val isAuthenticated = userSessionRepository.isCurrentlyUserLoggedIn()

            _state.update { it.copy(isAuthenticated = isAuthenticated) }

            if (isAuthenticated) {
                loadStarredRepos()
                syncIfNeeded()
            }
        }
    }

    private fun loadStarredRepos() {
        sceneScope.launch {
            combine(
                starredRepository.getAllStarred(),
                favouritesRepository.getAllFavorites(),
                userSessionRepository.getUser(),
                tweaksRepository.getStarredSortRule(),
            ) { starred, favorites, user, sortStored ->
                val sortRule = StarredSortRule.fromName(sortStored)
                val favoriteIds = favorites.map { it.repoId }.toSet()
                val currentLogin = user?.username

                val items =
                    starred.map {
                        it.toStarredRepositoryUi(
                            isFavorite = favoriteIds.contains(it.repoId),
                            isCurrentUserOwner =
                                currentLogin != null &&
                                    it.repoOwner.equals(currentLogin, ignoreCase = true),
                        )
                    }

                items.sortedWith(starredComparator(sortRule)) to sortRule
            }.flowOn(Dispatchers.Default)
                .collect { (starredRepos, sortRule) ->
                    updateState { current ->
                        val inferredHasMore =
                            if (hasLoadedPageMetadata) {
                                current.hasMore
                            } else {
                                current.hasMore || starredRepos.size >= STARRED_PAGE_SIZE
                            }
                        current.copy(
                            starredRepositories = starredRepos.toImmutableList(),
                            sortRule = sortRule,
                            isLoading = false,
                            hasMore = inferredHasMore,
                        )
                    }
                }
        }
    }

    private fun starredComparator(sortRule: StarredSortRule): Comparator<StarredRepositoryUi> =
        when (sortRule) {
            StarredSortRule.RecentlyStarred -> {
                compareByDescending<StarredRepositoryUi> { it.starredAt ?: Long.MIN_VALUE }
                    .thenBy { it.repoName.lowercase() }
            }

            StarredSortRule.NameAsc -> {
                compareBy<StarredRepositoryUi> {
                    it.repoName.lowercase()
                }.thenBy { it.repoOwner.lowercase() }
            }

            StarredSortRule.StarsDesc -> {
                compareByDescending<StarredRepositoryUi> { it.stargazersCount }
                    .thenBy { it.repoName.lowercase() }
            }
        }

    private fun syncIfNeeded() {
        sceneScope.launch {
            if (starredRepository.needsSync()) {
                syncStarredRepos()
            } else {
                val lastSync = starredRepository.getLastSyncTime()
                val subtitle = lastSyncSubtitle(lastSync)
                updateState { it.copy(lastSyncTime = lastSync, lastSyncSubtitle = subtitle) }
            }
        }
    }

    private fun syncStarredRepos(forceRefresh: Boolean = false) {
        if (syncJob?.isActive == true) return
        syncJob =
            sceneScope.launch {
                updateState { it.copy(isSyncing = true, errorMessage = null, lastSyncSubtitle = null) }

                val result = starredRepository.syncStarredPage(page = 1, forceRefresh = forceRefresh)

                result
                    .onSuccess { page ->
                        hasLoadedPageMetadata = true
                        val lastSync = starredRepository.getLastSyncTime()
                        val subtitle = lastSyncSubtitle(lastSync)
                        updateState {
                            it.copy(
                                isSyncing = false,
                                lastSyncTime = lastSync,
                                lastSyncSubtitle = subtitle,
                                currentPage = page.page.coerceAtLeast(1),
                                hasMore = page.hasMore,
                                loadMoreErrorMessage = null,
                            )
                        }
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        val subtitle = lastSyncSubtitle(_state.value.lastSyncTime)
                        val message = error.toUserMessage(Res.string.sync_starred_failed)
                        updateState {
                            it.copy(
                                isSyncing = false,
                                lastSyncSubtitle = subtitle,
                                errorMessage = message,
                            )
                        }
                    }
            }
    }

    private fun loadMore() {
        val current = _state.value
        if (current.isSyncing || current.isLoadingMore || !current.hasMore) return
        if (loadMoreJob?.isActive == true) return
        val nextPage = (current.currentPage + 1).coerceAtLeast(2)
        loadMoreJob =
            sceneScope.launch {
                updateState { it.copy(isLoadingMore = true, loadMoreErrorMessage = null) }
                val result = starredRepository.syncStarredPage(page = nextPage, forceRefresh = false)
                result
                    .onSuccess { page ->
                        hasLoadedPageMetadata = true
                        updateState {
                            it.copy(
                                isLoadingMore = false,
                                currentPage = page.page.coerceAtLeast(nextPage),
                                hasMore = page.hasMore,
                                loadMoreErrorMessage = null,
                            )
                        }
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        val message = error.toUserMessage(StarredRes.string.starred_load_more_failed)
                        updateState {
                            it.copy(
                                isLoadingMore = false,
                                loadMoreErrorMessage = message,
                            )
                        }
                    }
            }
    }

    override fun onCleared() {
        super.onCleared()
        syncJob?.cancel()
        loadMoreJob?.cancel()
    }

    fun onAction(action: StarredReposAction) {
        when (action) {
            StarredReposAction.OnNavigateBackClick,
            is StarredReposAction.OnRepositoryClick,
            is StarredReposAction.OnDeveloperProfileClick,
            StarredReposAction.OnSignInClick,
            -> {}

            StarredReposAction.OnRefresh -> {
                updateState { it.copy(searchQuery = "", loadMoreErrorMessage = null) }
                syncStarredRepos(forceRefresh = true)
            }

            StarredReposAction.OnRetrySync -> {
                syncStarredRepos(forceRefresh = true)
            }

            StarredReposAction.OnDismissError -> {
                updateState { it.copy(errorMessage = null) }
            }

            StarredReposAction.OnToggleShowAllStarred -> {
                updateState { it.copy(showAllStarred = !it.showAllStarred) }
            }

            StarredReposAction.OnLoadMore -> {
                loadMore()
            }

            is StarredReposAction.OnSearchChange -> {
                updateState { it.copy(searchQuery = action.query) }
            }

            is StarredReposAction.OnSortRuleSelected -> {
                sceneScope.launch {
                    try {
                        tweaksRepository.setStarredSortRule(action.sortRule.name)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
            }

            is StarredReposAction.OnToggleFavorite -> {
                sceneScope.launch {
                    val repo = action.repository

                    val favoriteRepo =
                        FavoriteRepo(
                            repoId = repo.repoId,
                            repoName = repo.repoName,
                            repoOwner = repo.repoOwner,
                            repoOwnerAvatarUrl = repo.repoOwnerAvatarUrl,
                            repoDescription = repo.repoDescription,
                            primaryLanguage = repo.primaryLanguage,
                            repoUrl = repo.repoUrl,
                            latestVersion = repo.latestRelease,
                            latestReleaseUrl = repo.latestReleaseUrl,
                            addedAt = Clock.System.now().toEpochMilliseconds(),
                            lastSyncedAt = Clock.System.now().toEpochMilliseconds(),
                        )

                    favouritesRepository.toggleFavorite(favoriteRepo)
                }
            }
        }
    }
}
