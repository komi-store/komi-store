package zed.rainxch.home.presentation.categorylist

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.userRetryIf
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import zed.rainxch.core.presentation.utils.toLoadErrorMessage
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.failed_to_load
import zed.rainxch.home.domain.model.HomeCategory
import zed.rainxch.home.domain.repository.HomeRepository
import zed.rainxch.home.presentation.model.toHomeRepoCardUi

class CategoryListViewModel(
    savedStateHandle: SavedStateHandle,
    private val homeRepository: HomeRepository,
    private val tweaksRepository: TweaksRepository,
) : ViewModel() {
    @Suppress("VisibleForTests")
    internal constructor(
        category: HomeCategory,
        homeRepository: HomeRepository,
        tweaksRepository: TweaksRepository,
    ) : this(
        savedStateHandle = SavedStateHandle().apply { set("category", category.name) },
        homeRepository = homeRepository,
        tweaksRepository = tweaksRepository,
    )

    private val route = savedStateHandle.toRoute<GithubStoreGraph.CategoryListScreen>()
    private val category: HomeCategory =
        runCatching { HomeCategory.valueOf(route.category) }.getOrDefault(HomeCategory.HOT_RELEASE)

    val sceneTicket: SceneTicket = SceneTicket(SceneSlot.StackScreen, "category:${category.name}:${hashCode()}")
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private val _state = MutableStateFlow(CategoryListState(category = category))
    val state = _state.asStateFlow()

    private val _events = Channel<CategoryListEvent>()
    val events = _events.receiveAsFlow()

    private var nextPage = 1
    private var loadJob: Job? = null
    private var loadMoreJob: Job? = null

    init {
        loadPage(initial = true, forceRefresh = false)
        sceneScope.launch {
            tweaksRepository.getRepoGridLayout().collect { grid ->
                _state.update { it.copy(isGridLayout = grid) }
            }
        }
    }

    fun onAction(action: CategoryListAction) {
        when (action) {
            CategoryListAction.OnLoadMore -> {
                if (canLoadMore()) {
                    loadPage(initial = false, forceRefresh = false)
                }
            }

            CategoryListAction.OnRefresh -> {
                loadJob?.cancel()
                loadMoreJob?.cancel()
                nextPage = 1
                _state.update {
                    it.copy(
                        cards = persistentListOf(),
                        hasMorePages = true,
                        errorMessage = null,
                    )
                }
                loadPage(initial = true, forceRefresh = true)
            }

            is CategoryListAction.OnRepoClick -> {
                sceneScope.launch {
                    _events.send(CategoryListEvent.NavigateToDetails(action.repoId, action.owner, action.repo))
                }
            }

            CategoryListAction.OnNavigateBack -> {}
        }
    }

    private fun canLoadMore(): Boolean {
        val current = _state.value
        val idle = !current.isLoading && !current.isLoadingMore
        val noActiveJob = loadJob?.isActive != true && loadMoreJob?.isActive != true
        return idle && current.hasMorePages && noActiveJob
    }

    private fun loadPage(
        initial: Boolean,
        forceRefresh: Boolean,
    ) {
        if (initial) {
            loadJob?.cancel()
            loadMoreJob?.cancel()
        } else if (loadJob?.isActive == true || loadMoreJob?.isActive == true) {
            return
        }
        val pageToLoad = nextPage
        val launched =
            sceneScope.launch(userRetryIf(forceRefresh)) {
                _state.update {
                    if (initial) it.copy(isLoading = true, isLoadingMore = false) else it.copy(isLoadingMore = true)
                }
                collectPage(pageToLoad, forceRefresh)
            }
        if (initial) {
            loadJob = launched
        } else {
            loadMoreJob = launched
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun collectPage(
        pageToLoad: Int,
        forceRefresh: Boolean,
    ) {
        val flow =
            when (category) {
                HomeCategory.HOT_RELEASE -> homeRepository.getHotReleaseRepositories(emptySet(), pageToLoad, forceRefresh)
                HomeCategory.TRENDING -> homeRepository.getTrendingRepositories(emptySet(), pageToLoad, forceRefresh)
                HomeCategory.MOST_POPULAR -> homeRepository.getMostPopular(emptySet(), pageToLoad, forceRefresh)
            }
        try {
            val paginated = flow.firstOrNull()
            if (paginated == null) {
                _state.update { it.copy(isLoading = false, isLoadingMore = false, hasMorePages = false) }
                return
            }
            val existing = _state.value.cards
            val incoming =
                paginated.repos.map { repo ->
                    toHomeRepoCardUi(
                        repo = repo,
                        isInstalled = false,
                        isUpdateAvailable = false,
                        isFavourite = false,
                        isStarred = false,
                        isSeen = false,
                        isCurrentUserOwner = false,
                    )
                }
            val existingIds = existing.map { it.id }.toHashSet()
            val merged = (existing + incoming.filter { it.id !in existingIds }).toImmutableList()
            nextPage = pageToLoad + 1
            _state.update {
                it.copy(
                    cards = merged,
                    isLoading = false,
                    isLoadingMore = false,
                    hasMorePages = incoming.isNotEmpty(),
                    errorMessage = null,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    isLoading = false,
                    isLoadingMore = false,
                    errorMessage = e.toLoadErrorMessage(Res.string.failed_to_load),
                )
            }
        }
    }

    override fun onCleared() {
        loadJob?.cancel()
        loadMoreJob?.cancel()
    }
}
