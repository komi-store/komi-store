package zed.rainxch.search.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import zed.rainxch.core.domain.helpers.ClipboardHelper
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.isDesktop
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.installation.hasActualUpdate
import zed.rainxch.core.domain.model.installation.isReallyInstalled
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.repository.BrowseFilterStore
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.HiddenReposRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.SeenReposRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.GatewayStatusObserver
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneCancelRegistration
import zed.rainxch.core.domain.scheduling.SceneRegistry
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.shouldAutoClearOn
import zed.rainxch.core.domain.scheduling.userRetryIf
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import zed.rainxch.core.presentation.model.DiscoveryRepositoryUi
import zed.rainxch.core.presentation.utils.toLoadErrorMessage
import zed.rainxch.core.presentation.utils.toUi
import zed.rainxch.domain.repository.SearchHistoryRepository
import zed.rainxch.domain.repository.SearchRepository
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.explore_error
import zed.rainxch.githubstore.core.presentation.res.failed_to_share_link
import zed.rainxch.githubstore.core.presentation.res.link_copied_to_clipboard
import zed.rainxch.githubstore.core.presentation.res.no_github_link_in_clipboard
import zed.rainxch.githubstore.core.presentation.res.rate_limit_exceeded
import zed.rainxch.githubstore.core.presentation.res.rate_limit_exceeded_retry_in
import zed.rainxch.githubstore.core.presentation.res.search_failed
import zed.rainxch.search.presentation.mappers.toDomain
import zed.rainxch.search.presentation.model.ProgrammingLanguageUi
import zed.rainxch.search.presentation.model.SearchSourceUi
import zed.rainxch.search.presentation.model.SortByUi
import zed.rainxch.search.presentation.utils.isEntirelyGithubUrls
import zed.rainxch.search.presentation.utils.parseGithubSearchInput
import zed.rainxch.search.presentation.utils.parseGithubUrls

class SearchViewModel(
    private val searchRepository: SearchRepository,
    private val installedAppsRepository: InstalledAppsRepository,
    private val syncInstalledAppsUseCase: SyncInstalledAppsUseCase,
    private val favouritesRepository: FavouritesRepository,
    private val starredRepository: StarredRepository,
    private val logger: KomiStoreLogger,
    private val shareManager: ShareManager,
    private val platform: Platform,
    private val clipboardHelper: ClipboardHelper,
    private val tweaksRepository: TweaksRepository,
    private val seenReposRepository: SeenReposRepository,
    private val searchHistoryRepository: SearchHistoryRepository,
    private val userSessionRepository: UserSessionRepository,
    private val hiddenReposRepository: HiddenReposRepository,
    private val browseFilterStore: BrowseFilterStore,
    private val initialPlatform: DiscoveryPlatform? = null,
    private val initialQuery: String? = null,
    private val gatewayStatusObserver: GatewayStatusObserver? = null,
    private val sceneRegistry: SceneRegistry? = null,
) : ViewModel() {
    private var hasLoadedInitialData = false
    private var currentSearchJob: Job? = null
    private var exploreJob: Job? = null
    val sceneTicket = SceneTicket(SceneSlot.SearchTab, "search:${hashCode()}")
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private var sceneRegistration: SceneCancelRegistration? = null
    private var isSceneVisible = true
    private var pendingPlatformDirty = false

    @Volatile
    private var initialSearchInFlight = false

    @Volatile
    private var interruptedInitialSearch = false
    private var currentPage = 1
    private var explorePage = 1
    private var lastExploreQuery = ""

    @Volatile
    private var currentUserLogin: String? = null
    private var accessNoticeCreatedGen: Long = 0L

    private val exploreLog = logger.withTag("SearchExplore")

    companion object {
        private const val MIN_QUERY_LENGTH = 2
    }

    private val _state = MutableStateFlow(SearchState(query = initialQuery.orEmpty()))
    val state =
        _state
            .onStart {
                if (!hasLoadedInitialData) {
                    initialPlatform?.let { platform ->
                        _state.update { it.copy(selectedSearchPlatform = platform) }
                    }

                    observeCurrentUser()
                    syncSystemState()

                    observeInstalledApps()
                    observeFavouriteApps()
                    observeStarredRepos()
                    observeSeenRepos()
                    observeHiddenRepos()
                    observeHideSeenEnabled()
                    observeRepoGridLayout()
                    observeCustomForgeHosts()
                    observeClipboardSetting()
                    observeSearchHistory()
                    checkClipboardForLinks()
                    observeGatewayStatus()
                    if (isDesktop()) observeBrowseFilter()
                    if (initialQuery != null) performSearch(isInitial = true)

                    hasLoadedInitialData = true
                }
            }.map {
                it.copy(
                    visibleRepos = computeVisibleRepos(it),
                    activeFilterCount = computeActiveFilterCount(it),
                )
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = _state.value,
            )

    private fun computeVisibleRepos(state: SearchState): ImmutableList<DiscoveryRepositoryUi> {
        val hidden = state.hiddenRepoIds
        val needsHideSeenFilter = state.isHideSeenEnabled && state.seenRepoIds.isNotEmpty()
        if (hidden.isEmpty() && !needsHideSeenFilter) return state.repositories
        return state.repositories
            .filter { repo ->
                repo.repository.id !in hidden &&
                    (!needsHideSeenFilter || repo.repository.id !in state.seenRepoIds)
            }.toImmutableList()
    }

    private fun computeActiveFilterCount(state: SearchState): Int {
        var count = 0
        if (state.selectedSource != SearchSourceUi.GitHub) count++
        if (state.selectedSearchPlatform != DiscoveryPlatform.All) count++
        if (state.selectedLanguage != ProgrammingLanguageUi.All) count++
        if (state.selectedSortBy != SortByUi.BestMatch) count++
        return count
    }

    private fun observeBrowseFilter() {
        sceneScope.launch {
            browseFilterStore.platform.collect { p ->
                if (p == _state.value.selectedSearchPlatform) return@collect
                if (isSceneVisible) {
                    onAction(SearchAction.OnPlatformTypeSelected(p))
                } else {
                    _state.update { it.copy(selectedSearchPlatform = p) }
                    pendingPlatformDirty = true
                    sceneRegistry?.markDirty(SceneSlot.SearchTab)
                }
            }
        }
    }

    private fun observeSeenRepos() {
        sceneScope.launch {
            seenReposRepository.getAllSeenRepoIds().collect { ids ->
                _state.update { current ->
                    current.copy(
                        seenRepoIds = ids,
                        repositories =
                            current.repositories
                                .map { repo ->
                                    repo.copy(isSeen = repo.repository.id in ids)
                                }.toImmutableList(),
                    )
                }
            }
        }
    }

    private fun observeRepoGridLayout() {
        sceneScope.launch {
            tweaksRepository.getRepoGridLayout().collect { grid ->
                _state.update { it.copy(isGridLayout = grid) }
            }
        }
    }

    private fun observeHideSeenEnabled() {
        sceneScope.launch {
            tweaksRepository.getHideSeenEnabled().collect { enabled ->
                _state.update { it.copy(isHideSeenEnabled = enabled) }
            }
        }
    }

    private fun observeCustomForgeHosts() {
        sceneScope.launch {
            tweaksRepository.getCustomForgeHosts().collect { hosts ->
                val base = listOf(SearchSourceUi.GitHub, SearchSourceUi.Codeberg)
                val extra =
                    hosts
                        .filter { it.isNotBlank() && !it.equals("codeberg.org", ignoreCase = true) }
                        .sorted()
                        .map { SearchSourceUi.CustomForge(it) }
                val all = (base + extra).toImmutableList()
                _state.update { current ->
                    val stillValid = all.contains(current.selectedSource)
                    current.copy(
                        availableSources = all,
                        selectedSource = if (stillValid) current.selectedSource else SearchSourceUi.GitHub,
                    )
                }
            }
        }
    }

    private fun observeHiddenRepos() {
        sceneScope.launch {
            hiddenReposRepository.getAllHiddenRepoIds().collect { ids ->
                _state.update { it.copy(hiddenRepoIds = ids) }
            }
        }
    }

    private fun observeCurrentUser() {
        sceneScope.launch {
            userSessionRepository.getUser().collect { user ->
                currentUserLogin = user?.username
                val login = user?.username
                _state.update { current ->
                    current.copy(
                        repositories =
                            current.repositories
                                .map { repo ->
                                    repo.copy(
                                        isCurrentUserOwner =
                                            login != null &&
                                                repo.repository.owner.login.equals(
                                                    login,
                                                    ignoreCase = true,
                                                ),
                                    )
                                }.toImmutableList(),
                    )
                }
            }
        }
    }

    private val _events = Channel<SearchEvent>(capacity = Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private fun syncSystemState() {
        sceneScope.launch {
            try {
                val result = syncInstalledAppsUseCase()
                if (result.isFailure) {
                    logger.warn("Initial sync had issues: ${result.exceptionOrNull()?.message}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Initial sync failed: ${e.message}")
            }
        }
    }

    private fun observeClipboardSetting() {
        sceneScope.launch {
            tweaksRepository.getAutoDetectClipboardLinks().collect { enabled ->
                _state.update { current ->
                    current.copy(
                        autoDetectClipboardEnabled = enabled,
                        clipboardLinks = if (enabled) current.clipboardLinks else persistentListOf(),
                        isClipboardBannerVisible = if (enabled) current.isClipboardBannerVisible else false,
                    )
                }
                if (enabled) checkClipboardForLinks()
            }
        }
    }

    private fun checkClipboardForLinks() {
        sceneScope.launch {
            val enabled = tweaksRepository.getAutoDetectClipboardLinks().first()
            if (!enabled) return@launch

            try {
                val clipText = clipboardHelper.getText() ?: return@launch
                val links = parseGithubUrls(clipText).toImmutableList()
                if (links.isNotEmpty()) {
                    _state.update {
                        it.copy(
                            clipboardLinks = links,
                            isClipboardBannerVisible = true,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.debug("Failed to read clipboard: ${e.message}")
            }
        }
    }

    private fun observeSearchHistory() {
        sceneScope.launch {
            searchHistoryRepository.getRecentSearches().collect { searches ->
                _state.update {
                    it.copy(recentSearches = searches.toImmutableList())
                }
            }
        }
    }

    private fun saveSearchToHistory(query: String) {
        val trimmed = query.trim()
        if (trimmed.length < MIN_QUERY_LENGTH) return
        sceneScope.launch {
            searchHistoryRepository.addSearch(trimmed)
        }
    }

    private fun observeInstalledApps() {
        sceneScope.launch {
            installedAppsRepository
                .getAllInstalledApps()
                .collect { installedApps ->
                    val installedMap = installedApps.groupBy { it.repoId }
                    _state.update { current ->
                        current.copy(
                            repositories =
                                current.repositories
                                    .map { searchRepo ->
                                        val apps = installedMap[searchRepo.repository.id].orEmpty()
                                        searchRepo.copy(
                                            isInstalled = apps.any { it.isReallyInstalled() },
                                            isUpdateAvailable = apps.any { it.hasActualUpdate() },
                                        )
                                    }.toImmutableList(),
                        )
                    }
                }
        }
    }

    private fun observeFavouriteApps() {
        sceneScope.launch {
            favouritesRepository.getAllFavorites().collect { favoriteRepos ->
                val installedMap = favoriteRepos.associateBy { it.repoId }
                _state.update { current ->
                    current.copy(
                        repositories =
                            current.repositories
                                .map { searchRepo ->
                                    val app = installedMap[searchRepo.repository.id]
                                    searchRepo.copy(
                                        isFavourite = app != null,
                                    )
                                }.toImmutableList(),
                    )
                }
            }
        }
    }

    private fun observeStarredRepos() {
        sceneScope.launch {
            starredRepository.getAllStarred().collect { starredRepos ->
                val installedMap = starredRepos.associateBy { it.repoId }
                _state.update { current ->
                    current.copy(
                        repositories =
                            current.repositories
                                .map { searchRepo ->
                                    val app = installedMap[searchRepo.repository.id]
                                    searchRepo.copy(isStarred = app != null)
                                }.toImmutableList(),
                    )
                }
            }
        }
    }

    private fun performSearch(
        isInitial: Boolean = false,
        isRetry: Boolean = false,
    ) {
        val query = _state.value.query.trim()
        if (query.isBlank() || query.length < MIN_QUERY_LENGTH) {
            if (query.isBlank()) {
                _state.update {
                    it.copy(
                        isLoading = false,
                        isLoadingMore = false,
                        repositories = persistentListOf(),
                        errorMessage = null,
                        totalCount = null,
                    )
                }
            }
            return
        }

        if (isInitial) {
            currentSearchJob?.cancel()
            exploreJob?.cancel()
            initialSearchInFlight = true
            interruptedInitialSearch = false
            currentPage = 1
            explorePage = 1
            lastExploreQuery = query
            _state.update {
                it.copy(
                    exploreStatus = SearchState.ExploreStatus.IDLE,
                    passthroughAttempted = null,
                    accessNotice = null,
                )
            }
        }

        currentSearchJob =
            sceneScope.launch(userRetryIf(isRetry)) {
                _state.update {
                    it.copy(
                        isLoading = isInitial,
                        isLoadingMore = !isInitial,
                        errorMessage = null,
                        accessNotice = if (isInitial) null else it.accessNotice,
                        repositories =
                            if (isInitial) {
                                persistentListOf()
                            } else {
                                it.repositories
                            },
                        totalCount = if (isInitial) null else it.totalCount,
                        passthroughAttempted =
                            if (isInitial) null else it.passthroughAttempted,
                    )
                }

                try {
                    val installedMap =
                        installedAppsRepository
                            .getAllInstalledApps()
                            .first()
                            .groupBy { it.repoId }
                    val favoritesMap =
                        favouritesRepository
                            .getAllFavorites()
                            .first()
                            .associateBy { it.repoId }
                    val starredReposMap =
                        starredRepository
                            .getAllStarred()
                            .first()
                            .associateBy { it.repoId }

                    searchRepository
                        .searchRepositories(
                            query = _state.value.query,
                            platform = _state.value.selectedSearchPlatform,
                            language = _state.value.selectedLanguage.toDomain(),
                            sortBy = _state.value.selectedSortBy.toDomain(),
                            sortOrder = _state.value.selectedSortOrder.toDomain(),
                            page = currentPage,
                            source = _state.value.selectedSource.toDomain(),
                        ).collect { paginatedRepos ->
                            currentPage = paginatedRepos.nextPageIndex

                            val seenIds = _state.value.seenRepoIds
                            val currentLogin = currentUserLogin

                            val newReposWithStatus =
                                paginatedRepos.repos.map { repo ->
                                    val apps = installedMap[repo.id].orEmpty()
                                    val favourite = favoritesMap[repo.id]
                                    val starred = starredReposMap[repo.id]

                                    DiscoveryRepositoryUi(
                                        isInstalled = apps.any { it.isReallyInstalled() },
                                        isFavourite = favourite != null,
                                        isStarred = starred != null,
                                        isSeen = repo.id in seenIds,
                                        isCurrentUserOwner =
                                            currentLogin != null &&
                                                repo.owner.login.equals(
                                                    currentLogin,
                                                    ignoreCase = true,
                                                ),
                                        isUpdateAvailable = apps.any { it.hasActualUpdate() },
                                        repository = repo.toUi(),
                                    )
                                }

                            _state.update { currentState ->
                                val mergedMap = LinkedHashMap<Long, DiscoveryRepositoryUi>()

                                currentState.repositories.forEach { r ->
                                    mergedMap[r.repository.id] = r
                                }

                                newReposWithStatus.forEach { r ->
                                    val existing = mergedMap[r.repository.id]
                                    if (existing == null) {
                                        mergedMap[r.repository.id] = r
                                    } else {
                                        mergedMap[r.repository.id] =
                                            existing.copy(
                                                isInstalled = r.isInstalled,
                                                isUpdateAvailable = r.isUpdateAvailable,
                                                isFavourite = r.isFavourite,
                                                isStarred = r.isStarred,
                                                repository = r.repository,
                                            )
                                    }
                                }

                                val allRepos = mergedMap.values.toImmutableList()

                                currentState.copy(
                                    repositories = allRepos,
                                    isLoading = allRepos.isEmpty(),
                                    isLoadingMore = allRepos.isNotEmpty(),
                                    hasMorePages = paginatedRepos.hasMore,
                                    totalCount = allRepos.size.takeIf { it > 0 },
                                    errorMessage = null,
                                    accessNotice = null,
                                    passthroughAttempted = paginatedRepos.passthroughAttempted,
                                )
                            }
                        }

                    _state.update {
                        it.copy(
                            isLoading = false,
                            isLoadingMore = false,
                            totalCount = it.repositories.size,
                        )
                    }
                } catch (e: GatewayAccessDeniedException) {
                    logger.warn("Search blocked by gateway: ${e.failureCode.wireName}")
                    accessNoticeCreatedGen = gatewayStatusObserver?.statusFlow?.value?.networkGeneration ?: 0L
                    _state.update {
                        it.copy(
                            isLoading = false,
                            isLoadingMore = false,
                            hasMorePages = true,
                            errorMessage = null,
                            accessNotice = e.notice,
                        )
                    }
                } catch (e: RateLimitException) {
                    logger.debug("Rate limit exceeded: ${e.message}")
                    val seconds = e.rateLimitInfo.timeUntilReset().inWholeSeconds
                    val message =
                        if (seconds > 0L) {
                            getString(Res.string.rate_limit_exceeded_retry_in, seconds.toInt())
                        } else {
                            getString(Res.string.rate_limit_exceeded)
                        }
                    _state.update {
                        it.copy(
                            isLoading = false,
                            isLoadingMore = false,
                            hasMorePages = true,
                            errorMessage = message,
                        )
                    }
                } catch (e: CancellationException) {
                    logger.debug("Search cancelled (expected): ${e.message}")
                    throw e
                } catch (e: Exception) {
                    logger.error("Search failed", e)
                    _state.update {
                        it.copy(
                            isLoading = false,
                            isLoadingMore = false,
                            // The page is still to come; the message keeps the list from asking for it again by itself.
                            hasMorePages = true,
                            errorMessage = e.toLoadErrorMessage(Res.string.search_failed),
                        )
                    }
                }
                if (isInitial) initialSearchInFlight = false
            }
    }

    private fun cancelSearchAndClearResults() {
        currentSearchJob?.cancel()
        exploreJob?.cancel()
        initialSearchInFlight = false
        interruptedInitialSearch = false
        _state.update {
            it.copy(
                repositories = persistentListOf(),
                isLoading = false,
                isLoadingMore = false,
                errorMessage = null,
                accessNotice = null,
                exploreStatus = SearchState.ExploreStatus.IDLE,
                totalCount = null,
            )
        }
    }

    fun onAction(action: SearchAction) {
        when (action) {
            is SearchAction.OnPlatformTypeSelected -> {
                if (_state.value.selectedSearchPlatform != action.searchPlatform) {
                    _state.update {
                        it.copy(selectedSearchPlatform = action.searchPlatform)
                    }
                    currentPage = 1

                    performSearch(isInitial = true)
                }
            }

            is SearchAction.OnSourceSelected -> {
                if (_state.value.selectedSource != action.source) {
                    _state.update {
                        it.copy(
                            selectedSource = action.source,
                            detectedLinks = parseGithubSearchInput(it.query, action.source),
                        )
                    }
                    currentPage = 1
                    performSearch(isInitial = true)
                }
            }

            is SearchAction.OnLanguageSelected -> {
                if (_state.value.selectedLanguage != action.language) {
                    _state.update {
                        it.copy(selectedLanguage = action.language)
                    }
                    currentPage = 1

                    performSearch(isInitial = true)
                }
            }

            is SearchAction.OnSearchChange -> {
                val links = parseGithubSearchInput(action.query, _state.value.selectedSource)
                _state.update {
                    it.copy(
                        query = action.query,
                        detectedLinks = links,
                    )
                }

                if (action.query.isBlank() || isEntirelyGithubUrls(action.query)) {
                    cancelSearchAndClearResults()
                }
            }

            SearchAction.OnToggleLanguageSheetVisibility -> {
                _state.update {
                    it.copy(isLanguageSheetVisible = !it.isLanguageSheetVisible)
                }
            }

            SearchAction.OnToggleFiltersSheet -> {
                _state.update {
                    it.copy(isFiltersSheetVisible = !it.isFiltersSheetVisible)
                }
            }

            SearchAction.OnSearchImeClick -> {
                if (_state.value.detectedLinks.isNotEmpty() && isEntirelyGithubUrls(_state.value.query)) {
                    val link = _state.value.detectedLinks.first()
                    sceneScope.launch {
                        _events.send(SearchEvent.NavigateToRepo(link.owner, link.repo))
                    }
                    return
                }

                currentPage = 1
                saveSearchToHistory(_state.value.query)
                performSearch(isInitial = true)
            }

            is SearchAction.OnShareClick -> {
                sceneScope.launch {
                    runCatching {
                        // The website only opens GitHub repos.
                        val repo = action.repo
                        val link = if (repo.sourceHost == null) "https://github-store.org/app?repo=${repo.fullName}" else repo.htmlUrl
                        shareManager.shareText(link)
                    }.onFailure { t ->
                        if (t is CancellationException) throw t
                        logger.error("Failed to share link: ${t.message}")
                        _events.send(
                            SearchEvent.OnMessage(getString(Res.string.failed_to_share_link)),
                        )
                        return@launch
                    }

                    if (platform != Platform.ANDROID) {
                        _events.send(SearchEvent.OnMessage(getString(Res.string.link_copied_to_clipboard)))
                    }
                }
            }

            is SearchAction.OnSortBySelected -> {
                if (_state.value.selectedSortBy != action.sortBy) {
                    _state.update {
                        it.copy(selectedSortBy = action.sortBy)
                    }
                    currentPage = 1

                    performSearch(isInitial = true)
                }
            }

            is SearchAction.OnSortOrderSelected -> {
                if (_state.value.selectedSortOrder != action.sortOrder) {
                    _state.update {
                        it.copy(selectedSortOrder = action.sortOrder)
                    }
                    currentPage = 1

                    performSearch(isInitial = true)
                }
            }

            SearchAction.OnToggleSortByDialogVisibility -> {
                _state.update {
                    it.copy(isSortByDialogVisible = !it.isSortByDialogVisible)
                }
            }

            SearchAction.LoadMore -> {
                if (!_state.value.isLoadingMore && !_state.value.isLoading && _state.value.hasMorePages) {
                    // The list never loads by itself while one of these shows, so this is a tap on Retry.
                    performSearch(isRetry = _state.value.errorMessage != null || _state.value.accessNotice != null)
                }
            }

            SearchAction.Retry -> {
                currentPage = 1

                performSearch(isInitial = true, isRetry = true)
            }

            SearchAction.OnClearClick -> {
                cancelSearchAndClearResults()
                _state.update {
                    it.copy(
                        query = "",
                        detectedLinks = persistentListOf(),
                    )
                }
            }

            is SearchAction.OpenGithubLink -> {
                sceneScope.launch {
                    _events.send(SearchEvent.NavigateToRepo(action.owner, action.repo))
                }
            }

            SearchAction.OnFabClick -> {
                sceneScope.launch {
                    try {
                        val clipText = clipboardHelper.getText()
                        if (clipText.isNullOrBlank()) {
                            _events.send(SearchEvent.OnMessage(getString(Res.string.no_github_link_in_clipboard)))
                            return@launch
                        }
                        val links = parseGithubUrls(clipText)
                        if (links.isEmpty()) {
                            _events.send(SearchEvent.OnMessage(getString(Res.string.no_github_link_in_clipboard)))
                            return@launch
                        }
                        if (links.size == 1) {
                            _events.send(
                                SearchEvent.NavigateToRepo(
                                    links.first().owner,
                                    links.first().repo,
                                ),
                            )
                        } else {
                            cancelSearchAndClearResults()
                            _state.update {
                                it.copy(
                                    query = clipText,
                                    detectedLinks = links,
                                )
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.error("Failed to read clipboard: ${e.message}")
                        _events.send(SearchEvent.OnMessage(getString(Res.string.no_github_link_in_clipboard)))
                    }
                }
            }

            SearchAction.DismissClipboardBanner -> {
                _state.update {
                    it.copy(isClipboardBannerVisible = false)
                }
            }

            is SearchAction.OnRepositoryClick -> {}

            SearchAction.OnNavigateBackClick -> {}

            is SearchAction.OnRepositoryDeveloperClick -> {}

            is SearchAction.OnHistoryItemClick -> {
                _state.update {
                    it.copy(
                        query = action.query,
                        detectedLinks = parseGithubSearchInput(action.query, it.selectedSource),
                    )
                }

                currentPage = 1
                saveSearchToHistory(action.query)
                performSearch(isInitial = true)
            }

            is SearchAction.OnRemoveHistoryItem -> {
                sceneScope.launch {
                    searchHistoryRepository.removeSearch(action.query)
                }
            }

            SearchAction.OnClearAllHistory -> {
                sceneScope.launch {
                    searchHistoryRepository.clearAll()
                }
            }

            SearchAction.ExploreFromGithub -> {
                performExplore()
            }

            SearchAction.OnDisableHideSeenForResults -> {
                sceneScope.launch {
                    tweaksRepository.setHideSeenEnabled(false)
                }
            }

            is SearchAction.OnHideRepository -> {
                val repo = action.repo
                sceneScope.launch {
                    try {
                        hiddenReposRepository.hide(
                            repoId = repo.id,
                            repoName = repo.name,
                            repoOwner = repo.owner.login,
                            repoOwnerAvatarUrl = repo.owner.avatarUrl,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        logger.warn("Hide repository failed for ${repo.id}: ${e.message}")
                    }
                }
            }

            is SearchAction.OnUndoHideRepository -> {
                sceneScope.launch {
                    try {
                        hiddenReposRepository.unhide(action.repoId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        logger.warn("Unhide repository failed for ${action.repoId}: ${e.message}")
                    }
                }
            }

            is SearchAction.OnMarkAsSeen -> {
                val repo = action.repo
                sceneScope.launch {
                    try {
                        seenReposRepository.markAsSeen(
                            repoId = repo.id,
                            repoName = repo.name,
                            repoOwner = repo.owner.login,
                            repoOwnerAvatarUrl = repo.owner.avatarUrl,
                            repoDescription = repo.description,
                            primaryLanguage = repo.language,
                            repoUrl = repo.htmlUrl,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        logger.warn("Mark as seen failed for ${repo.id}: ${e.message}")
                    }
                }
            }

            is SearchAction.OnMarkAsUnseen -> {
                sceneScope.launch {
                    try {
                        seenReposRepository.removeFromHistory(action.repoId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        logger.warn("Mark as unseen failed for ${action.repoId}: ${e.message}")
                    }
                }
            }
        }
    }

    private fun performExplore() {
        val query = _state.value.query.trim()
        val platformUi = _state.value.selectedSearchPlatform
        val prevStatus = _state.value.exploreStatus

        exploreLog.debug(
            "click: query='$query' platform=$platformUi " +
                "page=$explorePage lastQuery='$lastExploreQuery' status=$prevStatus",
        )

        val queryChanged = query != lastExploreQuery
        val alreadyRunningSameQuery = !queryChanged && exploreJob?.isActive == true
        if (query.isBlank() || prevStatus == SearchState.ExploreStatus.LOADING || alreadyRunningSameQuery) {
            exploreLog.debug("skipped: blank=${query.isBlank()} status=$prevStatus active=${exploreJob?.isActive}")
            return
        }

        if (queryChanged) {
            exploreLog.debug(
                "query changed ('$lastExploreQuery' -> '$query'); resetting page to 1",
            )
            exploreJob?.cancel()
            explorePage = 1
            lastExploreQuery = query
        }

        exploreJob =
            sceneScope.launch {
                _state.update {
                    it.copy(
                        exploreStatus = SearchState.ExploreStatus.LOADING,
                        accessNotice = null,
                    )
                }

                try {
                    val exploreResult =
                        searchRepository.exploreFromGithub(
                            query = query,
                            platform = platformUi,
                            page = explorePage,
                        )
                    val existingCount = _state.value.repositories.size
                    exploreLog.debug(
                        "response: items=${exploreResult.repos.size} " +
                            "returnedPage=${exploreResult.page} hasMore=${exploreResult.hasMore} " +
                            "existingVisible=$existingCount",
                    )

                    val before = _state.value.repositories.size
                    if (exploreResult.repos.isNotEmpty()) {
                        appendExploreResults(exploreResult.repos)
                    }
                    val added = _state.value.repositories.size - before
                    val dupes = exploreResult.repos.size - added

                    if (exploreResult.hasMore) {
                        explorePage++
                        exploreLog.debug(
                            "-> IDLE: appended=$added dupes=$dupes nextPage=$explorePage",
                        )
                        _state.update { it.copy(exploreStatus = SearchState.ExploreStatus.IDLE) }
                    } else {
                        exploreLog.debug(
                            "-> EXHAUSTED: appended=$added dupes=$dupes " +
                                "rawItems=${exploreResult.repos.size}",
                        )
                        _state.update { it.copy(exploreStatus = SearchState.ExploreStatus.EXHAUSTED) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: GatewayAccessDeniedException) {
                    exploreLog.warn("blocked by gateway: ${e.failureCode.wireName}")
                    accessNoticeCreatedGen = gatewayStatusObserver?.statusFlow?.value?.networkGeneration ?: 0L
                    _state.update {
                        it.copy(
                            exploreStatus = SearchState.ExploreStatus.IDLE,
                            accessNotice = e.notice,
                        )
                    }
                } catch (e: Exception) {
                    exploreLog.error("failed: ${e::class.simpleName}: ${e.message}", e)
                    _state.update { it.copy(exploreStatus = SearchState.ExploreStatus.IDLE) }
                    _events.send(SearchEvent.OnMessage(getString(Res.string.explore_error)))
                }
            }
    }

    private suspend fun appendExploreResults(newRepos: List<GithubRepoSummary>) {
        val installedMap =
            installedAppsRepository.getAllInstalledApps().first().groupBy { it.repoId }
        val favoritesMap = favouritesRepository.getAllFavorites().first().associateBy { it.repoId }
        val starredMap = starredRepository.getAllStarred().first().associateBy { it.repoId }
        val seenIds = _state.value.seenRepoIds
        val currentLogin = currentUserLogin

        val existingIds =
            _state.value.repositories
                .map { it.repository.id }
                .toSet()

        val deduped =
            newRepos
                .filter { it.id !in existingIds }
                .map { repo ->
                    val apps = installedMap[repo.id].orEmpty()
                    DiscoveryRepositoryUi(
                        isInstalled = apps.any { it.isReallyInstalled() },
                        isFavourite = favoritesMap[repo.id] != null,
                        isStarred = starredMap[repo.id] != null,
                        isSeen = repo.id in seenIds,
                        isCurrentUserOwner =
                            currentLogin != null &&
                                repo.owner.login.equals(currentLogin, ignoreCase = true),
                        isUpdateAvailable = apps.any { it.hasActualUpdate() },
                        repository = repo.toUi(),
                    )
                }

        if (deduped.isNotEmpty()) {
            _state.update { current ->
                current.copy(
                    repositories = (current.repositories + deduped).toImmutableList(),
                )
            }
        }
    }

    private fun observeGatewayStatus() {
        sceneScope.launch {
            userSessionRepository.isUserLoggedIn().collect { loggedIn ->
                if (loggedIn && _state.value.accessNotice == GatewayAccessNotice.AuthRequired) {
                    clearNoticeAndSearchAgain(GatewayAccessNotice.AuthRequired)
                }
            }
        }
        val observer = gatewayStatusObserver ?: return
        sceneScope.launch {
            observer.statusFlow.collect { status ->
                val currentNotice = _state.value.accessNotice ?: return@collect
                if (!currentNotice.shouldAutoClearOn(status, accessNoticeCreatedGen)) return@collect
                clearNoticeAndSearchAgain(currentNotice)
            }
        }
    }

    private fun clearNoticeAndSearchAgain(notice: GatewayAccessNotice) {
        _state.update { current ->
            if (current.accessNotice == notice) current.copy(accessNotice = null) else current
        }
        val hasQuery =
            _state.value.query
                .trim()
                .length >= MIN_QUERY_LENGTH
        if (_state.value.repositories.isNotEmpty() || !hasQuery) return
        if (isSceneVisible) {
            performSearch(isInitial = true)
        } else {
            // Behind the sign-in screen the gateway refuses Search's requests, so it waits until it is visible again.
            interruptedInitialSearch = true
        }
    }

    fun onSceneVisible() {
        isSceneVisible = true
        sceneRegistry?.enterVisible(sceneTicket)
        sceneRegistration?.unregister()
        sceneRegistration =
            sceneRegistry?.registerCancellation(sceneTicket) {
                cancelPendingReads()
            }
        val consumedDirty = (sceneRegistry?.consumeDirty(SceneSlot.SearchTab) == true) || pendingPlatformDirty
        pendingPlatformDirty = false
        val resumeInterrupted = interruptedInitialSearch
        interruptedInitialSearch = false
        if ((consumedDirty || resumeInterrupted) &&
            _state.value.query
                .trim()
                .length >= MIN_QUERY_LENGTH
        ) {
            performSearch(isInitial = true)
        }
    }

    fun onSceneInvisible() {
        isSceneVisible = false
        sceneRegistration?.unregister()
        sceneRegistration = null
        sceneRegistry?.markInvisibleBackable(sceneTicket)
        cancelPendingReads()
    }

    private fun cancelPendingReads() {
        if (initialSearchInFlight) {
            initialSearchInFlight = false
            interruptedInitialSearch = true
        }
        currentSearchJob?.cancel()
        currentSearchJob = null
        exploreJob?.cancel()
        exploreJob = null
        _state.update { current ->
            current.copy(
                isLoading = false,
                isLoadingMore = false,
                exploreStatus =
                    if (current.exploreStatus == SearchState.ExploreStatus.LOADING) {
                        SearchState.ExploreStatus.IDLE
                    } else {
                        current.exploreStatus
                    },
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        sceneRegistration?.unregister()
        sceneRegistration = null
        sceneRegistry?.close(sceneTicket)
        cancelPendingReads()
    }
}
