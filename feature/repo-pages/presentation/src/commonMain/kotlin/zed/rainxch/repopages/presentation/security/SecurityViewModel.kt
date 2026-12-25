package zed.rainxch.repopages.presentation.security

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import zed.rainxch.core.presentation.utils.toUserMessage
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.failed_to_load
import zed.rainxch.repopages.domain.repository.RepoPagesRepository

class SecurityViewModel(
    savedStateHandle: SavedStateHandle,
    private val repository: RepoPagesRepository,
) : ViewModel() {
    internal constructor(
        owner: String,
        repo: String,
        repository: RepoPagesRepository,
    ) : this(
        savedStateHandle = SavedStateHandle(mapOf("owner" to owner, "repo" to repo)),
        repository = repository,
    )

    private val route = savedStateHandle.toRoute<GithubStoreGraph.RepoSecurityScreen>()
    private val owner: String = route.owner
    private val repo: String = route.repo

    val sceneTicket: SceneTicket = SceneTicket(SceneSlot.StackScreen, "security:$owner/$repo:${hashCode()}")
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private val _state = MutableStateFlow(SecurityUiState())
    val state = _state.asStateFlow()

    init {
        load()
    }

    fun onAction(action: SecurityAction) {
        when (action) {
            SecurityAction.OnBackClick -> Unit
            SecurityAction.OnRetry -> load()
        }
    }

    private fun load() {
        sceneScope.launch {
            _state.update { it.copy(isLoading = true, errorMessage = null) }
            repository
                .getSecurityOverview(owner, repo)
                .onSuccess { overview ->
                    _state.update { it.copy(isLoading = false, overview = overview, errorMessage = null) }
                }.onFailure { e ->
                    _state.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = e.toUserMessage(Res.string.failed_to_load),
                        )
                    }
                }
        }
    }
}
