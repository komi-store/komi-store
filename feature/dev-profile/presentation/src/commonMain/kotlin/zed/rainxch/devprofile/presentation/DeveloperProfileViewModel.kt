package zed.rainxch.devprofile.presentation

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.repository.FavoriteRepo
import zed.rainxch.core.domain.repository.FavouritesRepository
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
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import zed.rainxch.core.presentation.utils.toLoadErrorMessage
import zed.rainxch.devprofile.domain.model.RepoFilterType
import zed.rainxch.devprofile.domain.model.RepoSortType
import zed.rainxch.devprofile.domain.repository.DeveloperProfileRepository
import zed.rainxch.githubstore.core.presentation.res.*
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

class DeveloperProfileViewModel(
    savedStateHandle: SavedStateHandle,
    private val repository: DeveloperProfileRepository,
    private val favouritesRepository: FavouritesRepository,
    private val logger: KomiStoreLogger? = null,
    private val sceneRegistry: SceneRegistry? = null,
    private val gatewayStatusObserver: GatewayStatusObserver? = null,
) : ViewModel() {
    @Suppress("VisibleForTests")
    internal constructor(
        username: String,
        repository: DeveloperProfileRepository,
        favouritesRepository: FavouritesRepository,
        sceneRegistry: SceneRegistry? = null,
        gatewayStatusObserver: GatewayStatusObserver? = null,
    ) : this(
        savedStateHandle = SavedStateHandle().apply { set("username", username) },
        repository = repository,
        favouritesRepository = favouritesRepository,
        sceneRegistry = sceneRegistry,
        gatewayStatusObserver = gatewayStatusObserver,
    )

    private val username: String =
        savedStateHandle.toRoute<GithubStoreGraph.DeveloperProfileScreen>().username

    @Volatile
    private var hasLoadedInitialData = false

    @Volatile
    private var reposLoaded = false

    @Volatile
    private var loadJob: Job? = null

    @Volatile
    private var contributionsJob: Job? = null

    @Volatile
    private var filterJob: Job? = null

    @Volatile
    private var accessNoticeCreatedGen: Long = 0L

    private val jobLock = Any()
    val sceneTicket = SceneTicket(SceneSlot.DeveloperProfile, "dev:$username:${hashCode()}")
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private var sceneRegistration: SceneCancelRegistration? = null

    private val _state = MutableStateFlow(DeveloperProfileState(username = username))
    val state =
        _state
            .onStart {
                if (!hasLoadedInitialData) {
                    hasLoadedInitialData = true
                    observeGatewayStatus()
                    loadDeveloperData()
                }
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = DeveloperProfileState(username = username),
            )

    private fun observeGatewayStatus() {
        val observer = gatewayStatusObserver ?: return
        sceneScope.launch {
            observer.statusFlow.collect {
                // Only the notice says that repositories are missing. It goes with a Retry or the next visit, which load them.
                if (_state.value.profile != null && !reposLoaded) return@collect
                if (clearLiftedNotice() is GatewayAccessNotice.CooldownActive && _state.value.profile == null) {
                    loadDeveloperData()
                }
            }
        }
    }

    private fun clearLiftedNotice(): GatewayAccessNotice? {
        val status = gatewayStatusObserver?.statusFlow?.value ?: return null
        val notice = _state.value.accessNotice?.takeIf { it.shouldAutoClearOn(status, accessNoticeCreatedGen) }
        if (notice != null) {
            _state.update { current ->
                if (current.accessNotice == notice) current.copy(accessNotice = null) else current
            }
        }
        return notice
    }

    private fun loadDeveloperData(isRetry: Boolean = false) {
        val job =
            synchronized(jobLock) {
                if (loadJob?.isInFlight == true) return
                val created =
                    sceneScope.launch(userRetryIf(isRetry), start = CoroutineStart.LAZY) {
                        try {
                            _state.update {
                                it.copy(
                                    isLoading = true,
                                    isLoadingRepos = false,
                                    errorMessage = null,
                                    accessNotice = null,
                                )
                            }

                            val profileResult = repository.getDeveloperProfile(username)
                            val profileError = profileResult.exceptionOrNull()
                            if (profileError != null) {
                                handleLoadFailure(profileError, Res.string.failed_to_load_profile)
                                return@launch
                            }
                            val profile = profileResult.getOrThrow()
                            ensureActive()
                            _state.update {
                                it.copy(
                                    profile = profile,
                                    isLoading = false,
                                    isLoadingRepos = true,
                                    isLoadingContributions = !profile.isOrganization,
                                )
                            }
                            if (!profile.isOrganization) {
                                loadContributions(isRetry)
                            }

                            loadRepositories()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            handleLoadFailure(e, Res.string.failed_to_load_profile)
                        }
                    }
                loadJob = created
                created
            }
        job.start()
    }

    private suspend fun loadRepositories() {
        val loaded =
            repository.getDeveloperRepositories(username).getOrElse { error ->
                handleLoadFailure(error, Res.string.failed_to_load_repositories)
                return
            }
        currentCoroutineContext().ensureActive()
        reposLoaded = loaded.refusal == null
        _state.update {
            it.copy(
                repositories = loaded.repositories.toImmutableList(),
                isLoading = false,
                isLoadingRepos = false,
                accessNotice = null,
            )
        }
        applyFiltersAndSort()
        loaded.refusal?.let { handleLoadFailure(it, Res.string.failed_to_load_repositories) }
    }

    private suspend fun handleLoadFailure(
        error: Throwable,
        fallbackRes: org.jetbrains.compose.resources.StringResource,
    ) {
        if (error is CancellationException) throw error
        val notice =
            when (error) {
                is GatewayAccessDeniedException -> {
                    error.notice
                }

                is RateLimitException -> {
                    GatewayAccessNotice.CooldownActive(
                        error.rateLimitInfo
                            .timeUntilReset()
                            .inWholeMilliseconds
                            .coerceAtLeast(MIN_COOLDOWN_NOTICE_MS),
                    )
                }

                else -> {
                    null
                }
            }
        if (notice != null) {
            accessNoticeCreatedGen = gatewayStatusObserver?.statusFlow?.value?.networkGeneration ?: 0L
            _state.update {
                it.copy(
                    isLoading = false,
                    isLoadingRepos = false,
                    errorMessage = null,
                    accessNotice = notice,
                )
            }
            return
        }
        logger?.error("Developer profile load failed", error)
        _state.update {
            it.copy(
                isLoading = false,
                isLoadingRepos = false,
                errorMessage = error.toLoadErrorMessage(fallbackRes),
            )
        }
    }

    private fun loadContributions(isRetry: Boolean = false) {
        var previous: Job? = null
        val job =
            synchronized(jobLock) {
                previous = contributionsJob
                val created =
                    sceneScope.launch(userRetryIf(isRetry), start = CoroutineStart.LAZY) {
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
                contributionsJob = created
                created
            }
        previous?.cancel()
        job.start()
    }

    private fun applyFiltersAndSort() {
        var previous: Job? = null
        val job =
            synchronized(jobLock) {
                previous = filterJob
                val created =
                    sceneScope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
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
                filterJob = created
                created
            }
        previous?.cancel()
        job.start()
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
                sceneScope.launch {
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
                loadDeveloperData(isRetry = true)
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
        val _ = clearLiftedNotice()
        val current = _state.value
        val needsResume =
            hasLoadedInitialData &&
                (current.profile == null || !reposLoaded) &&
                current.errorMessage == null &&
                current.accessNotice == null &&
                loadJob?.isInFlight != true
        if (needsResume) {
            loadDeveloperData()
        } else if (loadJob?.isInFlight != true) {
            if (reposLoaded) applyFiltersAndSort()
            val needsContributions =
                current.profile?.isOrganization == false &&
                    current.contributions == null &&
                    contributionsJob?.isInFlight != true
            if (needsContributions) {
                _state.update { it.copy(isLoadingContributions = true) }
                loadContributions()
            }
        }
    }

    fun onSceneParked() {
        sceneRegistration?.unregister()
        sceneRegistration = null
        sceneRegistry?.park(sceneTicket)
        cancelActiveScans()
    }

    private fun cancelActiveScans() {
        val toCancel =
            synchronized(jobLock) {
                val jobs = listOfNotNull(loadJob, contributionsJob, filterJob)
                loadJob = null
                contributionsJob = null
                filterJob = null
                jobs
            }
        toCancel.forEach { it.cancel() }
        _state.update {
            it.copy(
                isLoading = false,
                isLoadingRepos = false,
                isLoadingContributions = false,
            )
        }
    }

    override fun onCleared() {
        sceneRegistration?.unregister()
        sceneRegistration = null
        sceneRegistry?.close(sceneTicket)
        cancelActiveScans()
    }

    private companion object {
        const val MIN_COOLDOWN_NOTICE_MS = 1_000L
    }
}

private val Job.isInFlight: Boolean
    get() = !isCompleted && !isCancelled
