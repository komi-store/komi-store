package zed.rainxch.apps.presentation.starred

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import zed.rainxch.apps.domain.repository.AppsRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.userRetryIf
import zed.rainxch.core.presentation.utils.toLoadErrorMessage
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.sync_starred_failed
import zed.rainxch.core.domain.model.repository.StarredRepository as StarredRepoModel

class StarredPickerViewModel(
    private val userSessionRepository: UserSessionRepository,
    private val starredRepository: StarredRepository,
    private val installedAppsRepository: InstalledAppsRepository,
    @Suppress("UNUSED_PARAMETER") appsRepository: AppsRepository,
) : ViewModel() {
    val sceneTicket: SceneTicket = SceneTicket(SceneSlot.StackScreen, "starred-picker:${hashCode()}")
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private val _state = MutableStateFlow(StarredPickerState())
    val state = _state.asStateFlow()

    private fun updateState(transform: (StarredPickerState) -> StarredPickerState) {
        _state.update { current -> transform(current).withDerived() }
    }

    private fun StarredPickerState.withDerived(): StarredPickerState {
        val query = searchQuery.trim().lowercase()
        val filtered =
            candidates.filter { candidate ->
                if (!showWithoutApk && !candidate.hasApkRelease) return@filter false
                if (query.isBlank()) return@filter true
                candidate.owner.lowercase().contains(query) ||
                    candidate.name.lowercase().contains(query) ||
                    (candidate.description?.lowercase()?.contains(query) == true)
            }
        val sorted =
            when (sortRule) {
                StarredPickerSortRule.RecentlyStarred -> filtered.sortedByDescending { it.starredAt ?: 0L }
                StarredPickerSortRule.Alphabetical -> filtered.sortedBy { "${it.owner}/${it.name}".lowercase() }
                StarredPickerSortRule.MostStars -> filtered.sortedByDescending { it.stargazersCount }
            }
        return copy(
            apkCount = candidates.count { it.hasApkRelease },
            notCheckedCount = candidates.count { !it.hasApkRelease && !it.isReleaseChecked },
            trackedCount = candidates.count { it.isAlreadyTracked },
            visibleCandidates = sorted.toImmutableList(),
        )
    }

    private val _events = Channel<StarredPickerEvent>(capacity = Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private var scanJob: Job? = null
    private var backfillJob: Job? = null

    init {
        observeStarredBackfill()
        bootstrap()
    }

    private fun observeStarredBackfill() {
        backfillJob?.cancel()
        backfillJob =
            sceneScope.launch {
                starredRepository.getAllStarred().collect { starred ->
                    applyStarredBackfill(starred)
                }
            }
    }

    private suspend fun applyStarredBackfill(starred: List<StarredRepoModel>) {
        if (starred.isEmpty() && _state.value.candidates.isEmpty()) return
        val byRepoId = starred.associateBy { it.repoId }
        val tracked = trackedRepos()
        updateState { current ->
            if (current.candidates.isEmpty()) return@updateState current
            val updated =
                current.candidates.map { candidate ->
                    val repo = byRepoId[candidate.repoId] ?: return@map candidate
                    candidate.copy(
                        hasApkRelease = repo.latestVersion != null,
                        latestReleaseTag = repo.latestVersion,
                        isReleaseChecked = repo.isReleaseChecked,
                        stargazersCount = repo.stargazersCount,
                        description = repo.repoDescription ?: candidate.description,
                    )
                }
            // The background sync stores further pages while the picker is open.
            val knownIds = updated.map { it.repoId }.toSet()
            val candidates = updated + starred.filterNot { it.repoId in knownIds }.map { it.toCandidate(tracked) }
            current.copy(
                candidates = candidates.toImmutableList(),
                phase = StarredPickerState.Phase.Ready,
                totalStarred = candidates.size,
                scanProgress = candidates.count { candidate -> candidate.hasApkRelease },
                scanTotal = candidates.size,
                rateLimited = false,
            )
        }
    }

    fun onAction(action: StarredPickerAction) {
        when (action) {
            StarredPickerAction.OnNavigateBack -> {
                sceneScope.launch { _events.send(StarredPickerEvent.NavigateBack) }
            }

            StarredPickerAction.OnRetry -> {
                bootstrap(isRetry = true)
            }

            StarredPickerAction.OnResume -> {
                resume()
            }

            StarredPickerAction.OnLoadMore -> {
                loadMore()
            }

            is StarredPickerAction.OnSearchChange -> {
                updateState { it.copy(searchQuery = action.query) }
            }

            is StarredPickerAction.OnSortRuleSelected -> {
                updateState { it.copy(sortRule = action.rule) }
            }

            is StarredPickerAction.OnToggleWithoutApk -> {
                updateState { it.copy(showWithoutApk = action.show) }
            }

            is StarredPickerAction.OnCandidateClick -> {
                sceneScope.launch {
                    _events.send(
                        StarredPickerEvent.NavigateToDetails(
                            repoId = action.candidate.repoId,
                            owner = action.candidate.owner,
                            repo = action.candidate.name,
                        ),
                    )
                }
            }
        }
    }

    private fun bootstrap(isRetry: Boolean = false) {
        scanJob?.cancel()
        scanJob =
            sceneScope.launch(userRetryIf(isRetry)) {
                val isAuthenticated = userSessionRepository.isCurrentlyUserLoggedIn()
                updateState {
                    it.copy(
                        phase = StarredPickerState.Phase.LoadingStars,
                        isAuthenticated = isAuthenticated,
                        errorMessage = null,
                        rateLimited = false,
                    )
                }
                if (!isAuthenticated) {
                    updateState { it.copy(phase = StarredPickerState.Phase.Empty) }
                    return@launch
                }

                val sync =
                    if (starredRepository.needsSync()) {
                        starredRepository.syncStarredPage(page = 1, forceRefresh = false)
                    } else {
                        null
                    }
                val firstPage = sync?.getOrNull()
                val starred = starredRepository.getAllStarred().first()
                val loadError = sync?.exceptionOrNull()?.takeIf { starred.isEmpty() }
                if (loadError is CancellationException) throw loadError
                val errorMessage = loadError?.toLoadErrorMessage(Res.string.sync_starred_failed)
                val tracked = trackedRepos()
                val seedCandidates = starred.map { repo -> repo.toCandidate(tracked) }

                updateState {
                    it.copy(
                        phase =
                            if (seedCandidates.isEmpty()) {
                                StarredPickerState.Phase.Empty
                            } else {
                                StarredPickerState.Phase.Ready
                            },
                        totalStarred = seedCandidates.size,
                        candidates = seedCandidates.toImmutableList(),
                        scanProgress = seedCandidates.count { candidate -> candidate.hasApkRelease },
                        scanTotal = seedCandidates.size,
                        currentPage = firstPage?.page?.coerceAtLeast(1) ?: 1,
                        hasMore = firstPage?.hasMore ?: false,
                        errorMessage = errorMessage,
                        isLoadingMore = false,
                        loadMoreErrorMessage = null,
                    )
                }
                // Goes on with an unfinished round, also one of an earlier visit, and does nothing without one.
                starredRepository.startBackgroundFullSync()
            }
    }

    private fun resume() {
        updateState {
            it.copy(
                phase =
                    if (it.candidates.isEmpty()) {
                        StarredPickerState.Phase.Empty
                    } else {
                        StarredPickerState.Phase.Ready
                    },
                rateLimited = false,
                errorMessage = null,
            )
        }
    }

    @Suppress("LongMethod")
    private fun loadMore() {
        val current = _state.value
        if (current.phase != StarredPickerState.Phase.Ready ||
            current.isLoadingMore ||
            !current.hasMore
        ) {
            return
        }
        scanJob?.cancel()
        scanJob =
            sceneScope.launch(userRetryIf(current.loadMoreErrorMessage != null)) {
                updateState { it.copy(isLoadingMore = true, loadMoreErrorMessage = null) }
                val result =
                    runCatching {
                        starredRepository.syncStarredPage(
                            page = current.currentPage + 1,
                            forceRefresh = false,
                        )
                    }.getOrElse { Result.failure(it) }
                result.fold(
                    onSuccess = { page ->
                        val starred = starredRepository.getAllStarred().first()
                        val tracked = trackedRepos()
                        updateState { state ->
                            val existingIds = state.candidates.map { it.repoId }.toSet()
                            val added =
                                starred
                                    .filterNot { it.repoId in existingIds }
                                    .map { repo -> repo.toCandidate(tracked) }
                            state.copy(
                                candidates = (state.candidates + added).toImmutableList(),
                                totalStarred = state.totalStarred + added.size,
                                scanTotal = state.scanTotal + added.size,
                                scanProgress = state.scanProgress + added.count { it.hasApkRelease },
                                currentPage = page.page.coerceAtLeast(current.currentPage + 1),
                                hasMore = page.hasMore,
                                isLoadingMore = false,
                                loadMoreErrorMessage = null,
                            )
                        }
                        if (page.hasMore) {
                            starredRepository.startBackgroundFullSync()
                        }
                    },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        val message = error.toLoadErrorMessage(Res.string.sync_starred_failed)
                        updateState {
                            it.copy(
                                isLoadingMore = false,
                                loadMoreErrorMessage = message,
                            )
                        }
                    },
                )
            }
    }

    private suspend fun trackedRepos(): Set<String> =
        installedAppsRepository
            .getAllInstalledApps()
            .first()
            .map { app -> "${app.repoOwner.lowercase()}/${app.repoName.lowercase()}" }
            .toSet()

    private fun StarredRepoModel.toCandidate(tracked: Set<String>): StarredCandidateUi =
        StarredCandidateUi(
            repoId = repoId,
            owner = repoOwner,
            name = repoName,
            ownerAvatarUrl = repoOwnerAvatarUrl,
            description = repoDescription,
            stargazersCount = stargazersCount,
            starredAt = starredAt,
            hasApkRelease = latestVersion != null,
            isAlreadyTracked = "${repoOwner.lowercase()}/${repoName.lowercase()}" in tracked,
            latestReleaseTag = latestVersion,
            isReleaseChecked = isReleaseChecked,
        )
}
