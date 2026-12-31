package zed.rainxch.feed.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import zed.rainxch.core.domain.getPlatform
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.isDesktop
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.hasActualUpdate
import zed.rainxch.core.domain.model.installation.isReallyInstalled
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.repository.FeedCategory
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
import zed.rainxch.core.presentation.utils.toLoadErrorMessage
import zed.rainxch.feed.domain.repository.FeedRepository
import zed.rainxch.feed.presentation.model.toDiscoveryRepoUi
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.failed_to_share_link
import zed.rainxch.githubstore.core.presentation.res.feed_failed_to_load
import zed.rainxch.githubstore.core.presentation.res.link_copied_to_clipboard

@Suppress("LongParameterList")
class FeedViewModel(
    private val feedRepository: FeedRepository,
    private val installedAppsRepository: InstalledAppsRepository,
    private val favouritesRepository: FavouritesRepository,
    private val starredRepository: StarredRepository,
    private val seenReposRepository: SeenReposRepository,
    private val hiddenReposRepository: HiddenReposRepository,
    private val userSessionRepository: UserSessionRepository,
    private val tweaksRepository: TweaksRepository,
    private val browseFilterStore: BrowseFilterStore,
    private val logger: KomiStoreLogger,
    private val shareManager: ShareManager,
    private val gatewayStatusObserver: GatewayStatusObserver? = null,
    private val sceneRegistry: SceneRegistry? = null,
) : ViewModel() {
    private var hasLoadedInitialData = false
    private var loadJob: Job? = null
    private var pageJob: Job? = null
    val sceneTicket = SceneTicket(SceneSlot.ExploreTab, "explore")
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private var sceneRegistration: SceneCancelRegistration? = null
    private var isSceneVisible = true
    private var pendingPlatformDirty = false
    private var hasCompletedInitialLoad = false

    private var feedRepos: List<GithubRepoSummary> = emptyList()
    private var nextPage = 1
    private var hasMore = false
    private var isOffline = false
    private var scrollToTopOnReload = false
    private var selectedPlatform = detectedPlatform()
    private var selectedCategory = FeedCategory.All

    private var installedById: Map<Long, List<InstalledApp>> = emptyMap()
    private var favouriteIds: Set<Long> = emptySet()
    private var starredIds: Set<Long> = emptySet()
    private var seenIds: Set<Long> = emptySet()
    private var hiddenIds: Set<Long> = emptySet()
    private var isHideSeenEnabled = false
    private var currentUserLogin: String? = null
    private var accessNoticeCreatedGen: Long = 0L

    private val _state = MutableStateFlow(FeedState(selectedPlatform = selectedPlatform))
    val state: StateFlow<FeedState> =
        _state
            .onStart {
                if (!hasLoadedInitialData) {
                    selectedPlatform = browseFilterStore.platform.value
                    selectedCategory = browseFilterStore.category.value
                    _state.update {
                        it.copy(selectedPlatform = selectedPlatform, selectedCategory = selectedCategory)
                    }
                    observeCurrentUser()
                    observeInstalledApps()
                    observeFavourites()
                    observeStarredRepos()
                    observeSeenRepos()
                    observeHiddenRepos()
                    observeHideSeenEnabled()
                    observeFeedLayout()
                    observeBrowseFilter()
                    observeGatewayStatus()
                    reload(isRefresh = false)
                    hasLoadedInitialData = true
                }
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = FeedState(selectedPlatform = selectedPlatform),
            )

    private val _events = Channel<FeedEvent>(capacity = Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    fun onAction(action: FeedAction) {
        when (action) {
            FeedAction.OnRefresh -> {
                reload(isRefresh = true)
            }

            FeedAction.OnRetry -> {
                reload(isRefresh = false, isRetry = true)
            }

            FeedAction.OnLoadMore -> {
                loadMore()
            }

            FeedAction.OnPlatformPickerOpen -> {
                _state.update { it.copy(isPlatformPickerVisible = true) }
            }

            FeedAction.OnPlatformPickerDismiss -> {
                _state.update { it.copy(isPlatformPickerVisible = false) }
            }

            FeedAction.OnResetFilters -> {
                browseFilterStore.setCategory(FeedCategory.All)
                browseFilterStore.setPlatform(DiscoveryPlatform.All)
            }

            is FeedAction.OnPlatformSelected -> {
                _state.update { it.copy(isPlatformPickerVisible = false) }
                browseFilterStore.setPlatform(action.platform)
            }

            is FeedAction.OnCategorySelected -> {
                browseFilterStore.setCategory(action.category)
            }

            is FeedAction.OnShareClick -> {
                sceneScope.launch {
                    runCatching {
                        shareManager.shareText("https://github-store.org/app?repo=${action.repo.fullName}")
                    }.onFailure { t ->
                        logger.error("Failed to share link: ${t.message}")
                        _events.send(FeedEvent.OnMessage(getString(Res.string.failed_to_share_link)))
                        return@launch
                    }
                    if (isDesktop()) {
                        _events.send(FeedEvent.OnMessage(getString(Res.string.link_copied_to_clipboard)))
                    }
                }
            }

            is FeedAction.OnHideRepository -> {
                sceneScope.launch {
                    val repo = action.repo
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

            is FeedAction.OnReposVisible -> {
                viewModelScope.launch { feedRepository.markShown(action.repoIds) }
            }

            is FeedAction.OnMarkAsSeen -> {
                sceneScope.launch {
                    val repo = action.repo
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

            is FeedAction.OnMarkAsUnseen -> {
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

            FeedAction.OnSearchClick,
            FeedAction.OnProfileClick,
            is FeedAction.OnRepoClick,
            -> {}
        }
    }

    private fun reload(
        isRefresh: Boolean,
        isRetry: Boolean = isRefresh,
    ) {
        loadJob?.cancel()
        pageJob?.cancel()
        loadJob =
            sceneScope.launch(userRetryIf(isRetry)) {
                _state.update {
                    it.copy(
                        isRefreshing = isRefresh,
                        isLoading = !isRefresh && feedRepos.isEmpty(),
                        errorMessage = null,
                        accessNotice = null,
                    )
                }
                loadPage(page = 1, replace = true, forceRefresh = isRefresh)
            }
    }

    private fun loadMore() {
        if (!hasMore || _state.value.isLoadingMore || _state.value.isLoading) return
        pageJob?.cancel()
        // The list never loads by itself while one of these shows, so this is a tap on Retry.
        val isRetry = _state.value.errorMessage != null || _state.value.accessNotice != null
        pageJob =
            sceneScope.launch(userRetryIf(isRetry)) {
                loadPage(page = nextPage, replace = false, forceRefresh = false)
            }
    }

    private suspend fun loadPage(
        page: Int,
        replace: Boolean,
        forceRefresh: Boolean,
    ) {
        if (!replace) _state.update { it.copy(isLoadingMore = true, errorMessage = null) }

        feedRepository.getFeed(selectedPlatform, page, forceRefresh).fold(
            onSuccess = { feedPage -> handleFeedLoadSuccess(feedPage, replace) },
            onFailure = { error -> handleFeedLoadFailure(error, page) },
        )
    }

    private suspend fun handleFeedLoadSuccess(
        feedPage: zed.rainxch.feed.domain.model.FeedPage,
        replace: Boolean,
    ) {
        feedRepos =
            if (replace) {
                feedPage.items
            } else {
                val existing = feedRepos.mapTo(HashSet()) { it.id }
                feedRepos + feedPage.items.filter { it.id !in existing }
            }
        nextPage = feedPage.page + 1
        hasMore = feedPage.hasMore
        isOffline = feedPage.isOffline
        hasCompletedInitialLoad = true
        _state.update {
            it.copy(
                isLoading = false,
                isRefreshing = false,
                isLoadingMore = false,
                errorMessage = null,
                accessNotice = null,
            )
        }
        rebuild()
        if (replace && scrollToTopOnReload) {
            scrollToTopOnReload = false
            _events.send(FeedEvent.OnScrollToTop)
        }
    }

    private suspend fun handleFeedLoadFailure(
        error: Throwable,
        page: Int,
    ) {
        if (error is CancellationException) throw error
        if (error is GatewayAccessDeniedException) {
            logger.warn("Feed blocked by gateway (page $page): ${error.failureCode.wireName}")
            accessNoticeCreatedGen = gatewayStatusObserver?.statusFlow?.value?.networkGeneration ?: 0L
            _state.update {
                it.copy(
                    isLoading = false,
                    isRefreshing = false,
                    isLoadingMore = false,
                    errorMessage = null,
                    accessNotice = error.notice,
                )
            }
            return
        }
        logger.error("Feed load failed (page $page): ${error.message}")
        _state.update {
            it.copy(
                isLoading = false,
                isRefreshing = false,
                isLoadingMore = false,
                errorMessage =
                    if (feedRepos.isEmpty() || page > 1) {
                        error.toLoadErrorMessage(Res.string.feed_failed_to_load)
                    } else {
                        it.errorMessage
                    },
            )
        }
    }

    private fun rebuild() {
        val visible =
            feedRepos
                .filter { repo -> repo.id !in hiddenIds && (!isHideSeenEnabled || repo.id !in seenIds) }
                .filter { repo -> selectedCategory.matches(repo.topicCodes) }
                .map { it.toCard() }
                .toImmutableList()

        _state.update {
            it.copy(
                repos = visible,
                hasMore = hasMore,
                isOffline = isOffline,
            )
        }
    }

    private fun GithubRepoSummary.toCard() =
        toDiscoveryRepoUi(
            isInstalled = installedById[id].orEmpty().any { it.isReallyInstalled() },
            isUpdateAvailable = installedById[id].orEmpty().any { it.hasActualUpdate() },
            isFavourite = id in favouriteIds,
            isStarred = id in starredIds,
            isSeen = id in seenIds,
            isCurrentUserOwner =
                currentUserLogin != null &&
                    owner.login.equals(currentUserLogin, ignoreCase = true),
        )

    private fun observeBrowseFilter() {
        sceneScope.launch {
            browseFilterStore.platform.collect { p ->
                if (p != selectedPlatform) {
                    // hasMore too, or a failed load would make the empty list ask for more without end.
                    feedRepos = emptyList()
                    hasMore = false
                    rebuild()
                    selectedPlatform = p
                    _state.update { it.copy(selectedPlatform = p) }
                    scrollToTopOnReload = true
                    if (isSceneVisible) {
                        reload(isRefresh = false)
                    } else {
                        pendingPlatformDirty = true
                        sceneRegistry?.markDirty(SceneSlot.ExploreTab)
                    }
                }
            }
        }
        sceneScope.launch {
            browseFilterStore.category.collect { c ->
                if (c != selectedCategory) {
                    selectedCategory = c
                    _state.update { it.copy(selectedCategory = c) }
                    rebuild()
                    _events.send(FeedEvent.OnScrollToTop)
                }
            }
        }
    }

    private fun observeGatewayStatus() {
        sceneScope.launch {
            userSessionRepository.isUserLoggedIn().collect { loggedIn ->
                if (!loggedIn) return@collect
                _state.update { current ->
                    if (current.accessNotice == GatewayAccessNotice.AuthRequired) {
                        current.copy(accessNotice = null)
                    } else {
                        current
                    }
                }
            }
        }
        val observer = gatewayStatusObserver ?: return
        sceneScope.launch {
            observer.statusFlow.collect { status ->
                val currentNotice = _state.value.accessNotice ?: return@collect
                if (!currentNotice.shouldAutoClearOn(status, accessNoticeCreatedGen)) return@collect
                _state.update { current ->
                    if (current.accessNotice == currentNotice) current.copy(accessNotice = null) else current
                }
                if (currentNotice is GatewayAccessNotice.CooldownActive && feedRepos.isEmpty()) {
                    reload(isRefresh = false)
                }
            }
        }
    }

    private fun detectedPlatform(): DiscoveryPlatform =
        when (getPlatform()) {
            Platform.ANDROID -> DiscoveryPlatform.Android
            Platform.WINDOWS -> DiscoveryPlatform.Windows
            Platform.MACOS -> DiscoveryPlatform.Macos
            Platform.LINUX -> DiscoveryPlatform.Linux
        }

    private fun observeInstalledApps() {
        sceneScope.launch {
            installedAppsRepository.getAllInstalledApps().collect { apps ->
                installedById = apps.groupBy { it.repoId }
                rebuild()
            }
        }
    }

    private fun observeFavourites() {
        sceneScope.launch {
            favouritesRepository.getAllFavorites().collect { favourites ->
                favouriteIds = favourites.map { it.repoId }.toSet()
                rebuild()
            }
        }
    }

    private fun observeStarredRepos() {
        sceneScope.launch {
            starredRepository.getAllStarred().collect { starred ->
                starredIds = starred.map { it.repoId }.toSet()
                rebuild()
            }
        }
    }

    private fun observeSeenRepos() {
        sceneScope.launch {
            seenReposRepository.getAllSeenRepoIds().collect { ids ->
                seenIds = ids
                rebuild()
            }
        }
    }

    private fun observeHiddenRepos() {
        sceneScope.launch {
            hiddenReposRepository.getAllHiddenRepoIds().collect { ids ->
                hiddenIds = ids
                rebuild()
            }
        }
    }

    private fun observeFeedLayout() {
        sceneScope.launch {
            tweaksRepository.getRepoGridLayout().collect { grid ->
                _state.update { it.copy(isGridLayout = grid) }
            }
        }
    }

    private fun observeHideSeenEnabled() {
        sceneScope.launch {
            tweaksRepository.getHideSeenEnabled().collect { enabled ->
                isHideSeenEnabled = enabled
                rebuild()
            }
        }
    }

    private fun observeCurrentUser() {
        sceneScope.launch {
            userSessionRepository.getUser().collect { user ->
                currentUserLogin = user?.username
                rebuild()
            }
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
        val consumedDirty = (sceneRegistry?.consumeDirty(SceneSlot.ExploreTab) == true) || pendingPlatformDirty
        pendingPlatformDirty = false
        if (!hasLoadedInitialData) return
        if (consumedDirty) {
            reload(isRefresh = false)
        } else if (!hasCompletedInitialLoad && loadJob?.isActive != true) {
            reload(isRefresh = false)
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
        // A platform change has already emptied the list, so without its reload Explore would stay empty.
        if (loadJob?.isActive == true && feedRepos.isEmpty()) pendingPlatformDirty = true
        loadJob?.cancel()
        loadJob = null
        pageJob?.cancel()
        pageJob = null
        _state.update {
            it.copy(
                isLoading = false,
                isRefreshing = false,
                isLoadingMore = false,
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
