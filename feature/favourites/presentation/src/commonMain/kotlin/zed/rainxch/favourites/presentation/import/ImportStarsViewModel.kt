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
import zed.rainxch.core.domain.model.error.RateLimitException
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
import zed.rainxch.core.domain.model.repository.StarredRepository as StarredRepoModel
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
    private var addAllJob: Job? = null

    private fun updateState(transform: (ImportStarsState) -> ImportStarsState) {
        _state.update(transform)
    }

    // A late answer for one user must not land in the list of the next one.
    private fun updateImport(
        username: String,
        transform: (ImportStarsState) -> ImportStarsState,
    ) {
        updateState { if (it.importedUsername == username) transform(it) else it }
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

            ImportStarsAction.OnCancelAddAll -> {
                addAllJob?.cancel()
                updateState { it.copy(isBulkAdding = false) }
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
        addAllJob?.cancel()
        addAllJob = null
        _state.value =
            _state.value.copy(
                phase = ImportStarsState.Phase.UsernameInput,
                candidates = persistentListOf(),
                importedUsername = null,
                searchQuery = "",
                errorMessage = null,
                isImporting = false,
                isBulkAdding = false,
                isAddAllPaused = false,
                bulkAddedCount = 0,
                currentPage = 1,
                nextCursor = null,
                totalCount = null,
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
                !current.isBulkAdding &&
                current.hasMore &&
                loadMoreJob?.isActive != true
        if (!canLoad) return
        loadMoreJob =
            sceneScope.launch(userRetryIf(current.loadMoreErrorMessage != null)) {
                updateState {
                    it.copy(isLoadingMore = true, isAddAllPaused = false, rateLimited = false, loadMoreErrorMessage = null)
                }
                fetchNextPage(username)
            }
    }

    private suspend fun fetchNextPage(username: String): Boolean {
        val current = _state.value
        val requestedPage = current.currentPage + 1
        val page =
            safeFetchUserPage(username, current.nextCursor, requestedPage).getOrElse { error ->
                if (error is CancellationException) throw error
                val rateLimited = error is RateLimitException
                val message =
                    if (rateLimited) null else error.toLoadErrorMessage(FavouritesRes.string.import_stars_load_more_failed)
                updateImport(username) {
                    it.copy(isLoadingMore = false, rateLimited = rateLimited, loadMoreErrorMessage = message)
                }
                return false
            }
        val favouritedIds = fetchFavouriteIds()
        updateImport(username) { it.withAppendedPage(page, requestedPage, favouritedIds) }
        return !page.rateLimited
    }

    private fun ImportStarsState.withAppendedPage(
        page: StarredPage,
        requestedPage: Int,
        favouritedIds: Set<Long>,
    ): ImportStarsState {
        val incoming = page.repositories.associate { it.repoId to it.toCandidate(favouritedIds) }
        val existingIds = candidates.map { it.repoId }.toSet()
        // A page that was cut off by the rate limit is loaded again and brings the missing answers.
        val refreshed = candidates.map { if (it.isReleaseChecked) it else incoming[it.repoId] ?: it }
        val appended = incoming.values.filterNot { it.repoId in existingIds }
        return copy(
            candidates = (refreshed + appended).toImmutableList(),
            currentPage = page.page.coerceAtLeast(requestedPage),
            nextCursor = page.nextCursor,
            totalCount = page.totalCount ?: totalCount,
            rateLimited = page.rateLimited,
            hasMore = page.hasMore,
            isLoadingMore = false,
            loadMoreErrorMessage = null,
        )
    }

    private fun StarredRepoModel.toCandidate(favouritedIds: Set<Long>): ImportCandidateUi =
        ImportCandidateUi(
            repoId = repoId,
            owner = repoOwner,
            name = repoName,
            ownerAvatarUrl = repoOwnerAvatarUrl,
            description = repoDescription,
            primaryLanguage = primaryLanguage,
            repoUrl = repoUrl,
            stargazersCount = stargazersCount,
            isAlreadyFavourited = repoId in favouritedIds,
            hasApp = latestVersion != null,
            isReleaseChecked = isReleaseChecked,
        )

    private fun importByUsername() {
        val username =
            _state.value.usernameQuery
                .trim()
                .trimStart('@')
        if (username.isEmpty() || !_state.value.isAuthenticated) return

        importJob?.cancel()
        loadMoreJob?.cancel()
        loadMoreJob = null
        addAllJob?.cancel()
        addAllJob = null
        importJob =
            sceneScope.launch {
                updateState {
                    it.copy(
                        isImporting = true,
                        errorMessage = null,
                        rateLimited = false,
                    )
                }

                val favouritedIds = fetchFavouriteIds()

                val result = safeFetchUserPage(username, cursor = null, page = 1)

                ensureActive()

                result.fold(
                    onSuccess = { page ->
                        val candidates = page.repositories.map { it.toCandidate(favouritedIds) }
                        updateState {
                            it.copy(
                                isImporting = false,
                                importedUsername = username,
                                candidates = candidates.toImmutableList(),
                                phase = ImportStarsState.Phase.Results,
                                currentPage = page.page.coerceAtLeast(1),
                                nextCursor = page.nextCursor,
                                totalCount = page.totalCount,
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
        if (addAllJob?.isActive == true) return
        loadMoreJob?.cancel()
        addAllJob =
            sceneScope.launch(userRetryIf(_state.value.isAddAllPaused)) {
                updateImport(username) {
                    it.copy(
                        isBulkAdding = true,
                        isAddAllPaused = false,
                        bulkAddedCount = if (it.isAddAllPaused) it.bulkAddedCount else 0,
                        rateLimited = false,
                        isLoadingMore = false,
                        loadMoreErrorMessage = null,
                    )
                }
                addLoadedApps(username)
                var canGoOn = true
                while (canGoOn && _state.value.hasMore) {
                    canGoOn = fetchNextPage(username)
                    addLoadedApps(username)
                }
                updateImport(username) { it.copy(isBulkAdding = false, isAddAllPaused = !canGoOn && it.hasMore) }
            }
    }

    private suspend fun fetchFavouriteIds(): Set<Long> =
        favouritesRepository
            .getAllFavorites()
            .first()
            .map { it.repoId }
            .toSet()

    private suspend fun addLoadedApps(username: String) {
        val liveIds = fetchFavouriteIds()
        updateImport(username) { it.withFavourited(liveIds) }
        val addedIds = mutableSetOf<Long>()
        try {
            addAsFavourites(_state.value.candidates.filter { it.hasApp && !it.isAlreadyFavourited }, addedIds)
        } finally {
            updateImport(username) {
                it.withFavourited(addedIds).copy(bulkAddedCount = it.bulkAddedCount + addedIds.size)
            }
        }
    }

    private suspend fun addAsFavourites(
        pending: List<ImportCandidateUi>,
        addedIds: MutableSet<Long>,
    ) {
        val now = Clock.System.now().toEpochMilliseconds()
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
    }

    private fun ImportStarsState.withFavourited(favouritedIds: Set<Long>): ImportStarsState =
        copy(
            candidates =
                candidates
                    .map { if (it.repoId in favouritedIds) it.copy(isAlreadyFavourited = true) else it }
                    .toImmutableList(),
        )
}
