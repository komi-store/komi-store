@file:OptIn(ExperimentalTime::class)

package zed.rainxch.devprofile.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.repository.FavoriteRepo
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.scheduling.SceneCancelRegistration
import zed.rainxch.core.domain.scheduling.SceneRegistry
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.presentation.utils.toUserMessage
import zed.rainxch.devprofile.domain.model.RepoFilterType
import zed.rainxch.devprofile.domain.model.RepoSortType
import zed.rainxch.devprofile.domain.repository.DeveloperProfileRepository
import zed.rainxch.githubstore.core.presentation.res.*
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

class DeveloperProfileViewModel(
    private val username: String,
    private val repository: DeveloperProfileRepository,
    private val favouritesRepository: FavouritesRepository,
    private val sceneRegistry: SceneRegistry? = null,
) : ViewModel() {
    private var hasLoadedInitialData = false
    private var reposLoaded = false
    private var loadJob: Job? = null
    private var contributionsJob: Job? = null
    private var filterJob: Job? = null
    private val sceneTicket = SceneTicket(SceneSlot.DeveloperProfile, "dev:$username:${hashCode()}")
    private var sceneRegistration: SceneCancelRegistration? = null

    private val _state = MutableStateFlow(DeveloperProfileState(username = username))
    val state =
        _state
            .onStart {
                if (!hasLoadedInitialData) {
                    loadDeveloperData()
                    hasLoadedInitialData = true
                }
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = DeveloperProfileState(username = username),
            )

    private fun loadDeveloperData() {
        if (loadJob?.isActive == true) return
        loadJob =
            viewModelScope.launch {
                try {
                    _state.update {
                        it.copy(
                            isLoading = true,
                            isLoadingRepos = false,
                            errorMessage = null,
                        )
                    }

                    val profileResult = repository.getDeveloperProfile(username)
                    val profileError = profileResult.exceptionOrNull()
                    if (profileError != null) {
                        rethrowIfCancelled(profileError)
                        _state.update {
                            it.copy(
                                isLoading = false,
                                errorMessage = profileError.toUserMessage(Res.string.failed_to_load_profile),
                            )
                        }
                        return@launch
                    }
                    val profile = profileResult.getOrThrow()
                    _state.update {
                        it.copy(
                            profile = profile,
                            isLoading = false,
                            isLoadingRepos = true,
                            isLoadingContributions = !profile.isOrganization,
                        )
                    }
                    if (!profile.isOrganization) {
                        loadContributions()
                    }

                    val reposResult = repository.getDeveloperRepositories(username)
                    val reposError = reposResult.exceptionOrNull()
                    if (reposError != null) {
                        rethrowIfCancelled(reposError)
                        _state.update {
                            it.copy(
                                isLoading = false,
                                isLoadingRepos = false,
                                errorMessage = reposError.toUserMessage(Res.string.failed_to_load_repositories),
                            )
                        }
                    } else {
                        reposLoaded = true
                        _state.update {
                            it.copy(
                                repositories = reposResult.getOrThrow().toImmutableList(),
                                isLoading = false,
                                isLoadingRepos = false,
                            )
                        }
                        applyFiltersAndSort()
                    }
                } catch (_: RateLimitException) {
                    _state.update {
                        it.copy(isLoading = false, isLoadingRepos = false)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _state.update {
                        it.copy(
                            isLoading = false,
                            isLoadingRepos = false,
                            errorMessage = e.toUserMessage(Res.string.failed_to_load_profile),
                        )
                    }
                }
            }
    }

    private fun rethrowIfCancelled(error: Throwable) {
        if (error is CancellationException) throw error
    }

    private fun loadContributions() {
        contributionsJob?.cancel()
        contributionsJob =
            viewModelScope.launch {
                repository
                    .getContributionCalendar(username)
                    .onSuccess { cal ->
                        _state.update {
                            it.copy(
                                contributions = cal,
                                isLoadingContributions = false,
                            )
                        }
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        _state.update { it.copy(isLoadingContributions = false) }
                    }
            }
    }

    private fun applyFiltersAndSort() {
        filterJob?.cancel()
        filterJob =
            viewModelScope.launch(Dispatchers.Default) {
                val currentState = _state.value
                var filtered = currentState.repositories

                if (currentState.searchQuery.isNotBlank()) {
                    val query = currentState.searchQuery.lowercase()
                    filtered =
                        filtered
                            .filter { repo ->
                                repo.name.lowercase().contains(query) ||
                                    repo.description?.lowercase()?.contains(query) == true
                            }.toImmutableList()
                }

                filtered =
                    when (currentState.currentFilter) {
                        RepoFilterType.WITH_RELEASES -> {
                            filtered.filter { it.hasReleases }.toImmutableList()
                        }

                        RepoFilterType.WITH_INSTALLABLE -> {
                            filtered.filter { it.hasInstallableAssets }.toImmutableList()
                        }

                        RepoFilterType.INSTALLED -> {
                            filtered.filter { it.isInstalled }.toImmutableList()
                        }

                        RepoFilterType.FAVORITES -> {
                            filtered.filter { it.isFavorite }.toImmutableList()
                        }
                    }

                filtered =
                    when (currentState.currentSort) {
                        RepoSortType.UPDATED -> {
                            filtered
                                .sortedByDescending { it.updatedAt }
                                .toImmutableList()
                        }

                        RepoSortType.STARS -> {
                            filtered
                                .sortedByDescending { it.stargazersCount }
                                .toImmutableList()
                        }

                        RepoSortType.NAME -> {
                            filtered.sortedBy { it.name.lowercase() }.toImmutableList()
                        }
                    }

                _state.update { it.copy(filteredRepositories = filtered) }
            }
    }

    fun onAction(action: DeveloperProfileAction) {
        when (action) {
            DeveloperProfileAction.OnNavigateBackClick,
            is DeveloperProfileAction.OnRepositoryClick,
            is DeveloperProfileAction.OnOpenLink,
            is DeveloperProfileAction.OnNavigateToUser,
            -> {}

            is DeveloperProfileAction.OnFilterChange -> {
                _state.update { it.copy(currentFilter = action.filter) }
                applyFiltersAndSort()
            }

            is DeveloperProfileAction.OnSortChange -> {
                _state.update { it.copy(currentSort = action.sort) }
                applyFiltersAndSort()
            }

            is DeveloperProfileAction.OnSearchQueryChange -> {
                _state.update { it.copy(searchQuery = action.query) }
                applyFiltersAndSort()
            }

            is DeveloperProfileAction.OnToggleFavorite -> {
                viewModelScope.launch {
                    val repo = action.repository

                    val favoriteRepo =
                        FavoriteRepo(
                            repoId = repo.id,
                            repoName = repo.name,
                            repoOwner = repo.fullName.split("/")[0],
                            repoOwnerAvatarUrl = _state.value.profile?.avatarUrl ?: "",
                            repoDescription = repo.description,
                            primaryLanguage = repo.language,
                            repoUrl = repo.htmlUrl,
                            latestVersion = repo.latestVersion,
                            latestReleaseUrl = null,
                            addedAt = Clock.System.now().toEpochMilliseconds(),
                            lastSyncedAt = Clock.System.now().toEpochMilliseconds(),
                        )

                    favouritesRepository.toggleFavorite(favoriteRepo)

                    _state.update { state ->
                        val updatedRepos =
                            state.repositories
                                .map {
                                    if (it.id == repo.id) {
                                        it.copy(isFavorite = !it.isFavorite)
                                    } else {
                                        it
                                    }
                                }.toImmutableList()

                        state.copy(repositories = updatedRepos)
                    }
                    applyFiltersAndSort()
                }
            }

            DeveloperProfileAction.OnDismissError -> {
                _state.update { it.copy(errorMessage = null) }
            }

            DeveloperProfileAction.OnRetry -> {
                loadDeveloperData()
            }
        }
    }

    fun onSceneVisible() {
        sceneRegistry?.enterVisible(sceneTicket)
        sceneRegistration?.unregister()
        sceneRegistration =
            sceneRegistry?.registerCancellation(sceneTicket) {
                cancelActiveScans()
            }
        val current = _state.value
        val needsResume =
            hasLoadedInitialData &&
                (current.profile == null || !reposLoaded) &&
                current.errorMessage == null &&
                loadJob?.isActive != true
        if (needsResume) {
            loadDeveloperData()
        }
    }

    fun onSceneParked() {
        sceneRegistration?.unregister()
        sceneRegistration = null
        sceneRegistry?.park(sceneTicket)
        cancelActiveScans()
    }

    private fun cancelActiveScans() {
        loadJob?.cancel()
        loadJob = null
        contributionsJob?.cancel()
        contributionsJob = null
        filterJob?.cancel()
        filterJob = null
        _state.update {
            it.copy(
                isLoading = false,
                isLoadingRepos = false,
                isLoadingContributions = false,
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        sceneRegistration?.unregister()
        sceneRegistration = null
        sceneRegistry?.close(sceneTicket)
        cancelActiveScans()
    }
}
