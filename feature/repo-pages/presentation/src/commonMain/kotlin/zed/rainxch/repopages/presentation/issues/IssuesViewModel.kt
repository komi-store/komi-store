package zed.rainxch.repopages.presentation.issues

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.WriteOutcome
import zed.rainxch.core.domain.scheduling.WriteSubmissionRunner
import zed.rainxch.core.domain.scheduling.userRetryIf
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import zed.rainxch.core.presentation.utils.toLoadErrorMessage
import zed.rainxch.core.presentation.utils.toUserMessage
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.failed_to_load
import zed.rainxch.githubstore.core.presentation.res.repo_pages_new_issue_created
import zed.rainxch.githubstore.core.presentation.res.repo_pages_new_issue_failed
import zed.rainxch.githubstore.core.presentation.res.repo_pages_new_issue_sign_in
import zed.rainxch.repopages.domain.model.IssueState
import zed.rainxch.repopages.domain.repository.RepoPagesRepository

class IssuesViewModel(
    savedStateHandle: SavedStateHandle,
    private val repository: RepoPagesRepository,
    private val userSessionRepository: UserSessionRepository,
    private val writeSubmissionRunner: WriteSubmissionRunner? = null,
) : ViewModel() {
    internal constructor(
        owner: String,
        repo: String,
        repository: RepoPagesRepository,
        userSessionRepository: UserSessionRepository,
        writeSubmissionRunner: WriteSubmissionRunner? = null,
    ) : this(
        savedStateHandle = SavedStateHandle(mapOf("owner" to owner, "repo" to repo)),
        repository = repository,
        userSessionRepository = userSessionRepository,
        writeSubmissionRunner = writeSubmissionRunner,
    )

    private val route = savedStateHandle.toRoute<GithubStoreGraph.RepoIssuesScreen>()
    private val owner: String = route.owner
    private val repo: String = route.repo

    val sceneTicket: SceneTicket = SceneTicket(SceneSlot.StackScreen, "issues:$owner/$repo:${hashCode()}")
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private val writeRunner: WriteSubmissionRunner by lazy {
        writeSubmissionRunner ?: WriteSubmissionRunner()
    }
    private val _state = MutableStateFlow(IssuesUiState())
    val state = _state.asStateFlow()

    private val _events = Channel<IssuesEvent>()
    val events = _events.receiveAsFlow()

    private var requestGeneration = 0
    private var loadJob: Job? = null
    private var loadMoreJob: Job? = null
    private var isSceneHidden = false

    init {
        load(IssueState.OPEN)
        viewModelScope.launch {
            userSessionRepository
                .isUserLoggedIn()
                .distinctUntilChanged()
                .collect { loggedIn ->
                    val shouldRetry = loggedIn && _state.value.isAuthRequired && !isSceneHidden
                    _state.update { it.copy(isLoggedIn = loggedIn) }
                    if (shouldRetry) {
                        load(_state.value.filter)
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
        if (current.errorMessage != null && (current.isLoggedIn || !current.isAuthRequired)) {
            load(current.filter)
        }
    }

    fun onAction(action: IssuesAction) {
        when (action) {
            IssuesAction.OnBackClick,
            is IssuesAction.OnOpenIssue,
            -> {
                return
            }

            IssuesAction.OnDismissNewIssue -> {
                dismissNewIssue()
            }

            is IssuesAction.OnFilterChange -> {
                if (_state.value.filter != action.state || _state.value.errorMessage != null) {
                    load(action.state)
                }
            }

            IssuesAction.OnLoadMore -> {
                loadNextPage()
            }

            is IssuesAction.OnNewIssueBodyChange -> {
                onNewIssueBodyChange(action.body)
            }

            is IssuesAction.OnNewIssueTitleChange -> {
                onNewIssueTitleChange(action.title)
            }

            IssuesAction.OnOpenNewIssue -> {
                openNewIssue()
            }

            IssuesAction.OnRetry -> {
                load(_state.value.filter, isRetry = true)
            }

            IssuesAction.OnSubmitNewIssue -> {
                submitNewIssue()
            }
        }
    }

    private fun loadNextPage() {
        val current = _state.value
        if (current.isLoading || current.isLoadingMore || current.endReached || current.errorMessage != null) return
        if (loadJob?.isActive == true || loadMoreJob?.isActive == true) return
        loadMoreJob = loadPage(current.filter, current.page + 1, append = true, generation = requestGeneration)
    }

    private fun openNewIssue() {
        sceneScope.launch {
            if (!userSessionRepository.isCurrentlyUserLoggedIn()) {
                _events.send(IssuesEvent.OnMessage(getString(Res.string.repo_pages_new_issue_sign_in)))
                return@launch
            }
            _state.update { it.copy(showNewIssueSheet = true) }
        }
    }

    private fun dismissNewIssue() {
        _state.update { it.copy(showNewIssueSheet = false) }
    }

    private fun onNewIssueTitleChange(text: String) {
        _state.update { it.copy(newIssueTitle = text) }
    }

    private fun onNewIssueBodyChange(text: String) {
        _state.update { it.copy(newIssueBody = text) }
    }

    private fun submitNewIssue() {
        val current = _state.value
        val title = current.newIssueTitle.trim()
        val body = current.newIssueBody.trim()
        val opKey = "issue:create:$owner/$repo"
        if (title.isEmpty() || current.isCreatingIssue || writeRunner.isInFlight(opKey)) return
        _state.update { it.copy(isCreatingIssue = true) }
        writeRunner.submit(
            key = opKey,
            block = { repository.createIssue(owner, repo, title, body) },
            onOutcome = { outcome ->
                when (outcome) {
                    is WriteOutcome.Succeeded -> {
                        _state.update {
                            it.copy(
                                isCreatingIssue = false,
                                showNewIssueSheet = false,
                                newIssueTitle = "",
                                newIssueBody = "",
                            )
                        }
                        _events.trySend(IssuesEvent.OnMessage(getString(Res.string.repo_pages_new_issue_created)))
                        load(IssueState.OPEN)
                    }

                    WriteOutcome.AlreadyInFlight -> {
                        return@submit
                    }

                    is WriteOutcome.TimedOut -> {
                        _state.update { it.copy(isCreatingIssue = false) }
                        _events.trySend(IssuesEvent.OnMessage(getString(Res.string.repo_pages_new_issue_failed)))
                    }

                    is WriteOutcome.Failed -> {
                        _state.update { it.copy(isCreatingIssue = false) }
                        _events.trySend(
                            IssuesEvent.OnMessage(outcome.error.toUserMessage(Res.string.repo_pages_new_issue_failed)),
                        )
                    }
                }
            },
        )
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
                issues = persistentListOf(),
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
            val response = repository.getIssues(owner, repo, filter, page)
            response
                .onSuccess { result ->
                    if (generation != requestGeneration) return@onSuccess
                    _state.update { st ->
                        val merged = if (append) st.issues + result.issues else result.issues
                        st.copy(
                            isLoading = false,
                            isLoadingMore = false,
                            issues = merged.toPersistentList(),
                            page = page,
                            endReached = !result.hasMore,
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
        super.onCleared()
        loadJob?.cancel()
        loadMoreJob?.cancel()
    }
}
