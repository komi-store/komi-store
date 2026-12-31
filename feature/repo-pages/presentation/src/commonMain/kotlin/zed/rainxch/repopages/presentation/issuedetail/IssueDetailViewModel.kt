package zed.rainxch.repopages.presentation.issuedetail

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import kotlinx.collections.immutable.minus
import kotlinx.collections.immutable.plus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.failed_to_load
import zed.rainxch.githubstore.core.presentation.res.repo_pages_comment_failed
import zed.rainxch.githubstore.core.presentation.res.repo_pages_comment_posted
import zed.rainxch.githubstore.core.presentation.res.repo_pages_comment_sign_in
import zed.rainxch.githubstore.core.presentation.res.repo_pages_react_failed
import zed.rainxch.githubstore.core.presentation.res.repo_pages_react_sign_in
import zed.rainxch.repopages.domain.model.RepoIssueDetail
import zed.rainxch.repopages.domain.repository.RepoPagesRepository

class IssueDetailViewModel(
    savedStateHandle: SavedStateHandle,
    private val repository: RepoPagesRepository,
    private val userSessionRepository: UserSessionRepository,
    private val writeSubmissionRunner: WriteSubmissionRunner? = null,
) : ViewModel() {
    @Suppress("VisibleForTests")
    internal constructor(
        owner: String,
        repo: String,
        issueNumber: Int,
        repository: RepoPagesRepository,
        userSessionRepository: UserSessionRepository,
    ) : this(
        savedStateHandle =
            SavedStateHandle().apply {
                set("owner", owner)
                set("repo", repo)
                set("issueNumber", issueNumber)
            },
        repository = repository,
        userSessionRepository = userSessionRepository,
    )

    private val route = savedStateHandle.toRoute<GithubStoreGraph.RepoIssueDetailScreen>()
    private val owner: String = route.owner
    private val repo: String = route.repo
    private val issueNumber: Int = route.issueNumber

    val sceneTicket: SceneTicket = SceneTicket(SceneSlot.StackScreen, "issue:$owner/$repo:$issueNumber:${hashCode()}")
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private val writeRunner: WriteSubmissionRunner by lazy {
        writeSubmissionRunner ?: WriteSubmissionRunner()
    }
    private val _state = MutableStateFlow(IssueDetailUiState(issueNumber = issueNumber))
    val state = _state.asStateFlow()

    private val _events = Channel<IssueDetailEvent>()
    val events = _events.receiveAsFlow()

    private var isSceneHidden = false

    init {
        load()
        viewModelScope.launch {
            userSessionRepository
                .isUserLoggedIn()
                .distinctUntilChanged()
                .collect { loggedIn ->
                    val shouldRetry = loggedIn && _state.value.isAuthRequired && !isSceneHidden
                    _state.update { it.copy(isLoggedIn = loggedIn) }
                    if (shouldRetry) {
                        load()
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
            load()
        }
    }

    fun onAction(action: IssueDetailAction) {
        when (action) {
            IssueDetailAction.OnBackClick -> {}

            is IssueDetailAction.OnCommentChange -> {
                _state.update { it.copy(commentText = action.comment) }
            }

            IssueDetailAction.OnPostComment -> {
                postComment()
            }

            is IssueDetailAction.OnReactComment -> {
                reactToComment(action.id)
            }

            IssueDetailAction.OnReactIssue -> {
                reactToIssue()
            }

            IssueDetailAction.OnRetryClick -> {
                load(isRetry = true)
            }
        }
    }

    private fun postComment() {
        val text = _state.value.commentText.trim()
        val opKey = "issue:comment:$owner/$repo:$issueNumber"
        if (text.isEmpty() || _state.value.isPostingComment || writeRunner.isInFlight(opKey)) return
        sceneScope.launch {
            if (!userSessionRepository.isCurrentlyUserLoggedIn()) {
                _events.send(IssueDetailEvent.OnMessage(getString(Res.string.repo_pages_comment_sign_in)))
                return@launch
            }
            _state.update { it.copy(isPostingComment = true) }
            writeRunner.submit(
                key = opKey,
                block = {
                    repository.addIssueComment(
                        owner = owner,
                        repo = repo,
                        number = issueNumber,
                        body = text,
                    )
                },
                onOutcome = { outcome ->
                    when (outcome) {
                        is WriteOutcome.Succeeded -> {
                            val comment = outcome.value
                            _state.update { st ->
                                val detail = st.detail
                                st.copy(
                                    isPostingComment = false,
                                    commentText = "",
                                    detail = detail?.copy(comments = detail.comments + comment),
                                )
                            }
                            _events.trySend(IssueDetailEvent.OnMessage(getString(Res.string.repo_pages_comment_posted)))
                        }

                        WriteOutcome.AlreadyInFlight -> {
                            return@submit
                        }

                        is WriteOutcome.TimedOut -> {
                            _state.update { it.copy(isPostingComment = false) }
                            _events.trySend(IssueDetailEvent.OnMessage(getString(Res.string.repo_pages_comment_failed)))
                        }

                        is WriteOutcome.Failed -> {
                            _state.update { it.copy(isPostingComment = false) }
                            _events.trySend(
                                IssueDetailEvent.OnMessage(
                                    outcome.error.toLoadErrorMessage(Res.string.repo_pages_comment_failed),
                                ),
                            )
                        }
                    }
                },
            )
        }
    }

    private fun reactToIssue() {
        val opKey = "issue:react:$owner/$repo:$issueNumber"
        if (_state.value.isReactingIssue || writeRunner.isInFlight(opKey)) return
        sceneScope.launch {
            if (!userSessionRepository.isCurrentlyUserLoggedIn()) {
                _events.send(IssueDetailEvent.OnMessage(getString(Res.string.repo_pages_react_sign_in)))
                return@launch
            }
            _state.update { st ->
                st.copy(
                    isReactingIssue = true,
                    detail = st.detail?.copy(reactionThumbsUp = st.detail.reactionThumbsUp + 1),
                )
            }
            writeRunner.submit(
                key = opKey,
                block = { repository.reactToIssue(owner = owner, repo = repo, number = issueNumber) },
                onOutcome = { outcome ->
                    when (outcome) {
                        is WriteOutcome.Succeeded -> {
                            val created = outcome.value
                            _state.update { st ->
                                st.copy(
                                    isReactingIssue = false,
                                    detail =
                                        if (created) {
                                            st.detail
                                        } else {
                                            st.detail?.copy(
                                                reactionThumbsUp = (st.detail.reactionThumbsUp - 1).coerceAtLeast(0),
                                            )
                                        },
                                )
                            }
                        }

                        WriteOutcome.AlreadyInFlight -> {
                            return@submit
                        }

                        is WriteOutcome.TimedOut -> {
                            rollbackIssueReaction()
                            _events.trySend(IssueDetailEvent.OnMessage(getString(Res.string.repo_pages_react_failed)))
                        }

                        is WriteOutcome.Failed -> {
                            rollbackIssueReaction()
                            _events.trySend(
                                IssueDetailEvent.OnMessage(
                                    outcome.error.toLoadErrorMessage(Res.string.repo_pages_react_failed),
                                ),
                            )
                        }
                    }
                },
            )
        }
    }

    private fun rollbackIssueReaction() {
        _state.update { st ->
            st.copy(
                isReactingIssue = false,
                detail =
                    st.detail?.copy(
                        reactionThumbsUp = (st.detail.reactionThumbsUp - 1).coerceAtLeast(0),
                    ),
            )
        }
    }

    private fun reactToComment(commentId: Long) {
        val opKey = "issue:comment-react:$owner/$repo:$commentId"
        if (commentId in _state.value.reactingCommentIds || writeRunner.isInFlight(opKey)) return
        sceneScope.launch {
            if (!userSessionRepository.isCurrentlyUserLoggedIn()) {
                _events.send(IssueDetailEvent.OnMessage(getString(Res.string.repo_pages_react_sign_in)))
                return@launch
            }
            _state.update { st ->
                st.copy(
                    reactingCommentIds = st.reactingCommentIds + commentId,
                    detail = st.detail?.bumpComment(commentId, +1),
                )
            }
            writeRunner.submit(
                key = opKey,
                block = { repository.reactToComment(owner, repo, commentId) },
                onOutcome = { outcome ->
                    when (outcome) {
                        is WriteOutcome.Succeeded -> {
                            val created = outcome.value
                            _state.update { st ->
                                st.copy(
                                    reactingCommentIds = st.reactingCommentIds - commentId,
                                    detail = if (created) st.detail else st.detail?.bumpComment(commentId, -1),
                                )
                            }
                        }

                        WriteOutcome.AlreadyInFlight -> {
                            return@submit
                        }

                        is WriteOutcome.TimedOut -> {
                            rollbackCommentReaction(commentId)
                            _events.trySend(IssueDetailEvent.OnMessage(getString(Res.string.repo_pages_react_failed)))
                        }

                        is WriteOutcome.Failed -> {
                            rollbackCommentReaction(commentId)
                            _events.trySend(
                                IssueDetailEvent.OnMessage(
                                    outcome.error.toLoadErrorMessage(Res.string.repo_pages_react_failed),
                                ),
                            )
                        }
                    }
                },
            )
        }
    }

    private fun rollbackCommentReaction(commentId: Long) {
        _state.update { st ->
            st.copy(
                reactingCommentIds = st.reactingCommentIds - commentId,
                detail = st.detail?.bumpComment(commentId, -1),
            )
        }
    }

    private fun load(isRetry: Boolean = false) {
        sceneScope.launch(userRetryIf(isRetry)) {
            _state.update { it.copy(isLoading = true, errorMessage = null, isAuthRequired = false) }
            repository
                .getIssueDetail(owner, repo, issueNumber)
                .onSuccess { detail ->
                    _state.update {
                        it.copy(
                            isLoading = false,
                            detail = detail,
                            errorMessage = null,
                            isAuthRequired = false,
                            issueNumber = issueNumber,
                        )
                    }
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    val authRequired = e is GatewayAccessDeniedException && e.notice == GatewayAccessNotice.AuthRequired
                    _state.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = e.toLoadErrorMessage(Res.string.failed_to_load),
                            isAuthRequired = authRequired,
                        )
                    }
                }
        }
    }

    private fun RepoIssueDetail.bumpComment(
        commentId: Long,
        delta: Int,
    ): RepoIssueDetail =
        copy(
            comments =
                comments.map { c ->
                    if (c.id == commentId) {
                        c.copy(reactionThumbsUp = (c.reactionThumbsUp + delta).coerceAtLeast(0))
                    } else {
                        c
                    }
                },
        )
}
