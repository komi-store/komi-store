package zed.rainxch.repopages.presentation.pulls

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.userRetryIf
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import zed.rainxch.core.presentation.utils.toLoadErrorMessage
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.failed_to_load
import zed.rainxch.repopages.domain.model.IssueState
import zed.rainxch.repopages.domain.repository.RepoPagesRepository

class PullsViewModel(
    savedStateHandle: SavedStateHandle,
    private val repository: RepoPagesRepository,
    private val userSessionRepository: UserSessionRepository? = null,
) : ViewModel() {
    @Suppress("VisibleForTests")
    internal constructor(
        owner: String,
        repo: String,
        repository: RepoPagesRepository,
    ) : this(
        savedStateHandle =
            SavedStateHandle().apply {
                set("owner", owner)
                set("repo", repo)
            },
        repository = repository,
    )

    private val route = savedStateHandle.toRoute<GithubStoreGraph.RepoPullsScreen>()
    private val owner: String = route.owner
    private val repo: String = route.repo

    val sceneTicket: SceneTicket = SceneTicket(SceneSlot.StackScreen, "pulls:$owner/$repo:${hashCode()}")
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private val _state = MutableStateFlow(PullsUiState())
    val state = _state.asStateFlow()

    private var requestGeneration = 0
    private var loadJob: Job? = null
    private var loadMoreJob: Job? = null
    private var isSceneHidden = false
    private var isLoggedIn = false

    init {
        load(IssueState.OPEN)
        userSessionRepository?.let { session ->
            viewModelScope.launch {
                session
                    .isUserLoggedIn()
                    .distinctUntilChanged()
                    .collect { loggedIn ->
                        isLoggedIn = loggedIn
                        if (loggedIn && _state.value.isAuthRequired && !isSceneHidden) {
                            load(_state.value.filter)
                        }
                    }
            }
        }
    }

    fun onSceneLeft() {
        isSceneHidden = true
    }

    // The network refuses a hidden page, so a load that failed there or waited for the sign-in starts over here.
    fun onSceneEntered() {
        if (!isSceneHidden) return
        isSceneHidden = false
        val current = _state.value
        if (current.errorMessage != null && (isLoggedIn || !current.isAuthRequired)) {
            load(current.filter)
        }
    }

    fun onAction(action: PullsAction) {
        when (action) {
            PullsAction.OnBackClick -> Unit
            is PullsAction.OnOpenPull -> Unit
            is PullsAction.OnFilterChange -> setFilter(action.state)
            PullsAction.OnLoadMore -> loadNextPage()
            PullsAction.OnRetry -> load(_state.value.filter, isRetry = true)
        }
    }

    private fun setFilter(filter: IssueState) {
        if (_state.value.filter == filter && _state.value.errorMessage == null) return
        load(filter)
    }

    private fun loadNextPage() {
        val current = _state.value
        if (current.isLoading || current.isLoadingMore || current.endReached || current.errorMessage != null) return
        if (loadJob?.isActive == true || loadMoreJob?.isActive == true) return
        loadMoreJob = loadPage(current.filter, current.page + 1, append = true, generation = requestGeneration)
    }

    private fun load(
        filter: IssueState,
        isRetry: Boolean = false,
    ) {
        loadJob?.cancel()
        loadMoreJob?.cancel()
        requestGeneration += 1
        val generation = requestGeneration
        _state.update {
            it.copy(
                filter = filter,
                pulls = persistentListOf(),
                page = 1,
                endReached = false,
                errorMessage = null,
                isAuthRequired = false,
            )
        }
        loadJob = loadPage(filter, page = 1, append = false, generation = generation, isRetry = isRetry)
    }

    private fun loadPage(
        filter: IssueState,
        page: Int,
        append: Boolean,
        generation: Int,
        isRetry: Boolean = false,
    ): Job =
        sceneScope.launch(userRetryIf(isRetry)) {
            _state.update {
                if (append) {
                    it.copy(isLoadingMore = true)
                } else {
                    it.copy(isLoading = true, errorMessage = null, isAuthRequired = false)
                }
            }
            val response = repository.getPullRequests(owner, repo, filter, page)
            response
                .onSuccess { newPulls ->
                    if (generation != requestGeneration) return@onSuccess
                    _state.update { st ->
                        val merged = if (append) st.pulls + newPulls else newPulls
                        st.copy(
                            isLoading = false,
                            isLoadingMore = false,
                            pulls = merged.toPersistentList(),
                            page = page,
                            endReached = newPulls.size < PER_PAGE,
                            errorMessage = null,
                            isAuthRequired = false,
                        )
                    }
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    if (generation != requestGeneration) return@onFailure
                    val authRequired = e is GatewayAccessDeniedException && e.notice == GatewayAccessNotice.AuthRequired
                    _state.update {
                        it.copy(
                            isLoading = false,
                            isLoadingMore = false,
                            errorMessage = e.toLoadErrorMessage(Res.string.failed_to_load),
                            isAuthRequired = authRequired,
                        )
                    }
                }
        }

    override fun onCleared() {
        loadJob?.cancel()
        loadMoreJob?.cancel()
    }

    companion object {
        private const val PER_PAGE = 30
    }
}
