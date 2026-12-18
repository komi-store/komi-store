@file:OptIn(ExperimentalTime::class)

package zed.rainxch.favourites.presentation.import

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import zed.rainxch.core.domain.model.repository.FavoriteRepo
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.presentation.utils.toUserMessage
import zed.rainxch.favourites.presentation.res.import_stars_load_more_failed
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.sync_starred_failed
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import zed.rainxch.favourites.presentation.res.Res as FavouritesRes

class ImportStarsViewModel(
    private val starredRepository: StarredRepository,
    private val favouritesRepository: FavouritesRepository,
) : ViewModel() {
    val sceneTicket: SceneTicket = SceneTicket(SceneSlot.StackScreen, "import-stars:${hashCode()}")
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private val _state = MutableStateFlow(ImportStarsState())
    val state = _state.asStateFlow()

    private val _events = Channel<ImportStarsEvent>(capacity = Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private var importJob: Job? = null
    private var loadMoreJob: Job? = null

    private fun updateState(transform: (ImportStarsState) -> ImportStarsState) {
        _state.update { current -> transform(current).withDerived() }
    }

    private fun ImportStarsState.withDerived(): ImportStarsState {
        val query = searchQuery.trim().lowercase()
        val filtered =
            if (query.isBlank()) {
                candidates
            } else {
                candidates
                    .filter { candidate ->
                        candidate.name.lowercase().contains(query) ||
                            candidate.owner.lowercase().contains(query) ||
                            (candidate.description?.lowercase()?.contains(query) == true)
                    }.toImmutableList()
            }
        return copy(
            filteredCandidates = filtered,
            pendingCount = candidates.count { !it.isAlreadyFavourited },
        )
    }

    fun onAction(action: ImportStarsAction) {
        when (action) {
            ImportStarsAction.OnNavigateBack -> {
                sceneScope.launch { _events.send(ImportStarsEvent.NavigateBack) }
            }

            is ImportStarsAction.OnUsernameQueryChange -> {
                updateState { it.copy(usernameQuery = action.query, errorMessage = null) }
            }

            ImportStarsAction.OnImportClick -> {
                importByUsername()
            }

            ImportStarsAction.OnResetImport -> {
                importJob?.cancel()
                loadMoreJob?.cancel()
                loadMoreJob = null
                _state.value =
                    _state.value
                        .copy(
                            phase = ImportStarsState.Phase.UsernameInput,
                            candidates = persistentListOf(),
                            importedUsername = null,
                            searchQuery = "",
                            errorMessage = null,
                            isImporting = false,
                            isBulkAdding = false,
                            currentPage = 1,
                            hasMore = false,
                            isLoadingMore = false,
                            loadMoreErrorMessage = null,
                        ).withDerived()
            }

            ImportStarsAction.OnLoadMore -> {
                loadMore()
            }

            is ImportStarsAction.OnSearchChange -> {
                updateState { it.copy(searchQuery = action.query) }
            }

            ImportStarsAction.OnClearSearch -> {
                updateState { it.copy(searchQuery = "") }
            }

            is ImportStarsAction.OnToggleFavourite -> {
                toggleFavourite(action.candidate)
            }

            ImportStarsAction.OnAddAll -> {
                addAll()
            }

            is ImportStarsAction.OnCandidateClick -> {
                sceneScope.launch {
                    _events.send(
                        ImportStarsEvent.NavigateToDetails(
                            repoId = action.candidate.repoId,
                            owner = action.candidate.owner,
                            repo = action.candidate.name,
                        ),
                    )
                }
            }
        }
    }

    @Suppress("LongMethod", "ReturnCount")
    private fun loadMore() {
        val current = _state.value
        val username = current.importedUsername ?: return
        if (current.isImporting || current.isLoadingMore || !current.hasMore) return
        if (loadMoreJob?.isActive == true) return
        loadMoreJob =
            sceneScope.launch {
                updateState { it.copy(isLoadingMore = true, loadMoreErrorMessage = null) }
                val result =
                    runCatching {
                        starredRepository.fetchStarredPageForUsername(username, current.currentPage + 1)
                    }.getOrElse { Result.failure(it) }
                ensureActive()
                result.fold(
                    onSuccess = { page ->
                        val favouritedIds =
                            favouritesRepository
                                .getAllFavorites()
                                .first()
                                .map { it.repoId }
                                .toSet()
                        updateState { latest ->
                            val existingIds = latest.candidates.map { it.repoId }.toSet()
                            val appended =
                                page.repositories
                                    .filterNot { it.repoId in existingIds }
                                    .map { repo ->
                                        ImportCandidateUi(
                                            repoId = repo.repoId,
                                            owner = repo.repoOwner,
                                            name = repo.repoName,
                                            ownerAvatarUrl = repo.repoOwnerAvatarUrl,
                                            description = repo.repoDescription,
                                            primaryLanguage = repo.primaryLanguage,
                                            repoUrl = repo.repoUrl,
                                            stargazersCount = repo.stargazersCount,
                                            isAlreadyFavourited = repo.repoId in favouritedIds,
                                        )
                                    }
                            latest.copy(
                                candidates = (latest.candidates + appended).toImmutableList(),
                                currentPage = page.page.coerceAtLeast(current.currentPage + 1),
                                hasMore = page.hasMore,
                                isLoadingMore = false,
                                loadMoreErrorMessage = null,
                            )
                        }
                    },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        val message = error.toUserMessage(FavouritesRes.string.import_stars_load_more_failed)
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

    private fun importByUsername() {
        val username =
            _state.value.usernameQuery
                .trim()
                .trimStart('@')
        if (username.isEmpty()) return

        importJob?.cancel()
        loadMoreJob?.cancel()
        loadMoreJob = null
        importJob =
            sceneScope.launch {
                updateState {
                    it.copy(
                        isImporting = true,
                        errorMessage = null,
                    )
                }

                val favouritedIds =
                    favouritesRepository
                        .getAllFavorites()
                        .first()
                        .map { it.repoId }
                        .toSet()

                val result =
                    runCatching {
                        starredRepository.fetchStarredPageForUsername(username, page = 1)
                    }.getOrElse { Result.failure(it) }

                ensureActive()

                result.fold(
                    onSuccess = { page ->
                        val candidates =
                            page.repositories.map { repo ->
                                ImportCandidateUi(
                                    repoId = repo.repoId,
                                    owner = repo.repoOwner,
                                    name = repo.repoName,
                                    ownerAvatarUrl = repo.repoOwnerAvatarUrl,
                                    description = repo.repoDescription,
                                    primaryLanguage = repo.primaryLanguage,
                                    repoUrl = repo.repoUrl,
                                    stargazersCount = repo.stargazersCount,
                                    isAlreadyFavourited = repo.repoId in favouritedIds,
                                )
                            }
                        updateState {
                            it.copy(
                                isImporting = false,
                                importedUsername = username,
                                candidates = candidates.toImmutableList(),
                                phase = ImportStarsState.Phase.Results,
                                currentPage = page.page.coerceAtLeast(1),
                                hasMore = page.hasMore,
                                isLoadingMore = false,
                                loadMoreErrorMessage = null,
                            )
                        }
                    },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        val message = error.toUserMessage(Res.string.sync_starred_failed)
                        updateState {
                            it.copy(
                                isImporting = false,
                                errorMessage = message,
                            )
                        }
                    },
                )
            }
    }

    private fun toggleFavourite(candidate: ImportCandidateUi) {
        sceneScope.launch {
            val now = Clock.System.now().toEpochMilliseconds()
            val favourite =
                FavoriteRepo(
                    repoId = candidate.repoId,
                    repoName = candidate.name,
                    repoOwner = candidate.owner,
                    repoOwnerAvatarUrl = candidate.ownerAvatarUrl,
                    repoDescription = candidate.description,
                    primaryLanguage = candidate.primaryLanguage,
                    repoUrl = candidate.repoUrl,
                    latestVersion = null,
                    latestReleaseUrl = null,
                    addedAt = now,
                    lastSyncedAt = now,
                )

            val toggled = runCatching { favouritesRepository.toggleFavorite(favourite) }.isSuccess
            if (!toggled) return@launch

            updateState { current ->
                val updated =
                    current.candidates.map { candidateUi ->
                        if (candidateUi.repoId == candidate.repoId) {
                            candidateUi.copy(isAlreadyFavourited = !candidate.isAlreadyFavourited)
                        } else {
                            candidateUi
                        }
                    }
                current.copy(candidates = updated.toImmutableList())
            }
        }
    }

    private fun addAll() {
        sceneScope.launch {
            val pending = _state.value.candidates.filter { !it.isAlreadyFavourited }

            if (pending.isEmpty()) return@launch

            updateState { it.copy(isBulkAdding = true) }

            val now = Clock.System.now().toEpochMilliseconds()
            val addedIds = mutableSetOf<Long>()

            for (candidate in pending) {
                val favourite =
                    FavoriteRepo(
                        repoId = candidate.repoId,
                        repoName = candidate.name,
                        repoOwner = candidate.owner,
                        repoOwnerAvatarUrl = candidate.ownerAvatarUrl,
                        repoDescription = candidate.description,
                        primaryLanguage = candidate.primaryLanguage,
                        repoUrl = candidate.repoUrl,
                        latestVersion = null,
                        latestReleaseUrl = null,
                        addedAt = now,
                        lastSyncedAt = now,
                    )

                runCatching { favouritesRepository.toggleFavorite(favourite) }
                    .onSuccess { addedIds += candidate.repoId }
            }

            updateState { current ->
                val updated =
                    current.candidates.map { candidateUi ->
                        if (candidateUi.repoId in addedIds) {
                            candidateUi.copy(isAlreadyFavourited = true)
                        } else {
                            candidateUi
                        }
                    }

                current.copy(
                    candidates = updated.toImmutableList(),
                    isBulkAdding = false,
                )
            }
        }
    }
}
