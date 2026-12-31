package zed.rainxch.favourites.presentation.import

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.error.UserNotFoundException
import zed.rainxch.core.domain.model.repository.FavoriteRepo
import zed.rainxch.core.domain.model.repository.StarredPage
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.userRetryIf
import zed.rainxch.core.presentation.utils.toLoadErrorMessage
import zed.rainxch.favourites.presentation.res.import_stars_load_more_failed
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.failed_to_load_repositories
import zed.rainxch.githubstore.core.presentation.res.import_stars_user_not_found
import kotlin.time.Clock
import zed.rainxch.favourites.presentation.res.Res as FavouritesRes

@Suppress("TooManyFunctions")
class ImportStarsViewModel(
    private val starredRepository: StarredRepository,
    private val favouritesRepository: FavouritesRepository,
    private val userSessionRepository: UserSessionRepository,
    private val logger: KomiStoreLogger,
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
        _state.update(transform)
    }

    init {
        viewModelScope.launch {
            userSessionRepository.isUserLoggedIn().collect { loggedIn ->
                updateState { it.copy(isAuthenticated = loggedIn) }
            }
        }
        viewModelScope.launch {
            _state
                .distinctUntilChanged(ImportStarsState::hasSameFilterInputs)
                .map { it.withFilteredCandidates() }
                .flowOn(Dispatchers.Default)
                .collect { result -> _state.update { it.applyFilterResult(result) } }
        }
    }

    fun onAction(action: ImportStarsAction) {
        when (action) {
            ImportStarsAction.OnNavigateBack -> {
                sceneScope.launch { _events.send(ImportStarsEvent.NavigateBack) }
            }

            ImportStarsAction.OnSignInClick -> {
                sceneScope.launch { _events.send(ImportStarsEvent.NavigateToAuthentication) }
            }

            is ImportStarsAction.OnUsernameQueryChange -> {
                updateState { it.copy(usernameQuery = action.query, errorMessage = null) }
            }

            ImportStarsAction.OnImportClick -> {
                importByUsername()
            }

            ImportStarsAction.OnResetImport -> {
                resetImport()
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

    private fun resetImport() {
        importJob?.cancel()
        loadMoreJob?.cancel()
        loadMoreJob = null
        _state.value =
            _state.value.copy(
                phase = ImportStarsState.Phase.UsernameInput,
                candidates = persistentListOf(),
                importedUsername = null,
                searchQuery = "",
                errorMessage = null,
                isImporting = false,
                isBulkAdding = false,
                currentPage = 1,
                nextCursor = null,
                totalCount = null,
                scannedCount = 0,
                uncheckedCount = 0,
                rateLimited = false,
                hasMore = false,
                isLoadingMore = false,
                loadMoreErrorMessage = null,
            )
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun safeFetchUserPage(
        username: String,
        cursor: String?,
        page: Int,
    ): Result<StarredPage> =
        try {
            starredRepository.fetchStarredPageByCursorForUsername(username, cursor, page)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    private fun loadMore() {
        val current = _state.value
        val username = current.importedUsername
        val canLoad =
            username != null &&
                !current.isImporting &&
                !current.isLoadingMore &&
                current.hasMore &&
                loadMoreJob?.isActive != true
        if (!canLoad) return
        loadMoreJob =
            sceneScope.launch(userRetryIf(current.loadMoreErrorMessage != null)) {
                updateState { it.copy(isLoadingMore = true, loadMoreErrorMessage = null) }
                val result = safeFetchUserPage(username, current.nextCursor, current.currentPage + 1)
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
                            latest.withAppendedPage(page, current.currentPage + 1, favouritedIds)
                        }
                    },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        val message = error.toLoadErrorMessage(FavouritesRes.string.import_stars_load_more_failed)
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

    private fun ImportStarsState.withAppendedPage(
        page: StarredPage,
        requestedPage: Int,
        favouritedIds: Set<Long>,
    ): ImportStarsState {
        val existingIds = candidates.map { it.repoId }.toSet()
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
        return copy(
            candidates = (candidates + appended).toImmutableList(),
            currentPage = page.page.coerceAtLeast(requestedPage),
            nextCursor = page.nextCursor,
            totalCount = page.totalCount ?: totalCount,
            scannedCount = scannedCount + page.scannedCount,
            uncheckedCount = uncheckedCount + page.uncheckedCount,
            rateLimited = page.rateLimited,
            hasMore = page.hasMore,
            isLoadingMore = false,
            loadMoreErrorMessage = null,
        )
    }

    private fun importByUsername() {
        val username =
            _state.value.usernameQuery
                .trim()
                .trimStart('@')
        if (username.isEmpty() || !_state.value.isAuthenticated) return

        importJob?.cancel()
        loadMoreJob?.cancel()
        loadMoreJob = null
        importJob =
            sceneScope.launch {
                updateState {
                    it.copy(
                        isImporting = true,
                        errorMessage = null,
                        rateLimited = false,
                        uncheckedCount = 0,
                    )
                }

                val favouritedIds =
                    favouritesRepository
                        .getAllFavorites()
                        .first()
                        .map { it.repoId }
                        .toSet()

                val result = safeFetchUserPage(username, cursor = null, page = 1)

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
                                nextCursor = page.nextCursor,
                                totalCount = page.totalCount,
                                scannedCount = page.scannedCount,
                                uncheckedCount = page.uncheckedCount,
                                rateLimited = page.rateLimited,
                                hasMore = page.hasMore,
                                isLoadingMore = false,
                                loadMoreErrorMessage = null,
                            )
                        }
                    },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        logger.error("Stars import failed", error)
                        val message =
                            if (error is UserNotFoundException) {
                                getString(Res.string.import_stars_user_not_found)
                            } else {
                                error.toLoadErrorMessage(Res.string.failed_to_load_repositories)
                            }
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

            try {
                // It may have been changed in Details since the list was loaded.
                if (!candidate.isAlreadyFavourited) {
                    favouritesRepository.addFavorite(favourite)
                } else if (favouritesRepository.isFavoriteSync(candidate.repoId)) {
                    favouritesRepository.toggleFavorite(favourite)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }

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
        val username = _state.value.importedUsername ?: return
        sceneScope.launch {
            updateState { it.copy(isBulkAdding = true, loadMoreErrorMessage = null) }
            if (!fetchRemainingStarredPages(username)) return@launch

            val liveIds = fetchFavouriteIds()
            val pending = _state.value.candidates.filter { it.repoId !in liveIds }
            val addedIds = addCandidatesAsFavourites(pending)
            markCandidatesFavourited(addedIds + liveIds)
        }
    }

    private suspend fun fetchRemainingStarredPages(username: String): Boolean {
        while (_state.value.hasMore && !_state.value.rateLimited) {
            val nextPageNumber = _state.value.currentPage + 1
            val cursor = _state.value.nextCursor
            val page =
                safeFetchUserPage(username, cursor, nextPageNumber).getOrElse { error ->
                    val message = error.toLoadErrorMessage(FavouritesRes.string.import_stars_load_more_failed)
                    updateState { it.copy(loadMoreErrorMessage = message, isBulkAdding = false) }
                    return false
                }
            val liveIds = fetchFavouriteIds()
            updateState { latest -> latest.withAppendedPage(page, nextPageNumber, liveIds) }
        }
        return true
    }

    private suspend fun fetchFavouriteIds(): Set<Long> =
        favouritesRepository
            .getAllFavorites()
            .first()
            .map { it.repoId }
            .toSet()

    private suspend fun addCandidatesAsFavourites(pending: List<ImportCandidateUi>): Set<Long> {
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
            try {
                favouritesRepository.addFavorite(favourite)
                addedIds += candidate.repoId
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
        }
        return addedIds
    }

    private fun markCandidatesFavourited(favouritedIds: Set<Long>) {
        updateState { current ->
            val updated =
                current.candidates.map { candidateUi ->
                    if (candidateUi.repoId in favouritedIds) {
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
