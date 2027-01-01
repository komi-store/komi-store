package zed.rainxch.search.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.helpers.ClipboardHelper
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.repository.FeedCategory
import zed.rainxch.core.domain.model.repository.PaginatedDiscoveryRepositories
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.repository.BrowseFilterStore
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.HiddenReposRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.SeenReposRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.GatewayStatusObserver
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.core.domain.scheduling.SceneCancelRegistration
import zed.rainxch.core.domain.scheduling.SceneLifecycleStage
import zed.rainxch.core.domain.scheduling.SceneRegistry
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.UserRetry
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import zed.rainxch.domain.model.ExploreResult
import zed.rainxch.domain.model.ProgrammingLanguage
import zed.rainxch.domain.model.SearchSource
import zed.rainxch.domain.model.SortBy
import zed.rainxch.domain.model.SortOrder
import zed.rainxch.domain.repository.SearchHistoryRepository
import zed.rainxch.domain.repository.SearchRepository
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LongMethod")
class SearchConcurrencyAndNoticeTest {
    @Test
    fun onClearClickCancelsActiveSearchAndExploreJobs() =
        runBlocking {
            val searchStarted = CompletableDeferred<Unit>()
            val searchCancelled = CompletableDeferred<Boolean>()
            val exploreStarted = CompletableDeferred<Unit>()
            val exploreCancelled = CompletableDeferred<Boolean>()

            val searchRepo =
                object : SearchRepository {
                    override fun searchRepositories(
                        query: String,
                        platform: DiscoveryPlatform,
                        language: ProgrammingLanguage,
                        sortBy: SortBy,
                        sortOrder: SortOrder,
                        page: Int,
                        source: SearchSource,
                    ): Flow<PaginatedDiscoveryRepositories> =
                        flow {
                            if (query == "hang") {
                                searchStarted.complete(Unit)
                                try {
                                    delay(60_000L)
                                } catch (e: CancellationException) {
                                    searchCancelled.complete(true)
                                    throw e
                                }
                            } else {
                                emit(PaginatedDiscoveryRepositories(emptyList(), hasMore = false, nextPageIndex = 2))
                            }
                        }

                    override suspend fun exploreFromGithub(
                        query: String,
                        platform: DiscoveryPlatform,
                        page: Int,
                    ): ExploreResult {
                        exploreStarted.complete(Unit)
                        try {
                            delay(60_000L)
                        } catch (e: CancellationException) {
                            exploreCancelled.complete(true)
                            throw e
                        }
                        return ExploreResult(emptyList(), page = page, hasMore = false)
                    }
                }

            val observer =
                object : GatewayStatusObserver {
                    override val statusFlow = MutableStateFlow(GatewayUiStatus())
                }
            val vm = createSearchViewModel(searchRepo, observer)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.onAction(SearchAction.OnSearchChange("hang"))
                vm.onAction(SearchAction.OnSearchImeClick)
                withTimeout(5_000L) { searchStarted.await() }

                vm.onAction(SearchAction.OnClearClick)
                assertTrue(withTimeout(5_000L) { searchCancelled.await() })
                withTimeout(5_000L) {
                    while (vm.state.value.query
                            .isNotEmpty()
                    ) {
                        delay(10L)
                    }
                }
                assertEquals("", vm.state.value.query)

                vm.onAction(SearchAction.OnSearchChange("empty"))
                vm.onAction(SearchAction.OnSearchImeClick)
                withTimeout(5_000L) {
                    while (vm.state.value.isLoading) delay(10L)
                }
                vm.onAction(SearchAction.ExploreFromGithub)
                withTimeout(5_000L) { exploreStarted.await() }

                vm.onAction(SearchAction.OnClearClick)
                assertTrue(withTimeout(5_000L) { exploreCancelled.await() })
                withTimeout(5_000L) {
                    while (vm.state.value.query
                            .isNotEmpty()
                    ) {
                        delay(10L)
                    }
                }
                assertEquals("", vm.state.value.query)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun aSearchTheGatewayRefusedRunsAgainAfterSigningInOrRecovery() =
        runBlocking {
            val searchCalls = AtomicInteger(0)
            var isRefusing = true
            val statusFlow = MutableStateFlow(GatewayUiStatus(isAnonymousDirectRestricted = true))
            val observer =
                object : GatewayStatusObserver {
                    override val statusFlow: StateFlow<GatewayUiStatus> = statusFlow
                }

            val searchRepo =
                object : SearchRepository {
                    override fun searchRepositories(
                        query: String,
                        platform: DiscoveryPlatform,
                        language: ProgrammingLanguage,
                        sortBy: SortBy,
                        sortOrder: SortOrder,
                        page: Int,
                        source: SearchSource,
                    ): Flow<PaginatedDiscoveryRepositories> =
                        flow {
                            searchCalls.incrementAndGet()
                            if (isRefusing) {
                                throw GatewayAccessDeniedException(
                                    notice = GatewayAccessNotice.AuthRequired,
                                    failureCode = FailureCode.AuthRequired,
                                )
                            }
                            emit(
                                PaginatedDiscoveryRepositories(
                                    repos = listOf(sampleRepo(1L)),
                                    hasMore = false,
                                    nextPageIndex = 2,
                                ),
                            )
                        }

                    override suspend fun exploreFromGithub(
                        query: String,
                        platform: DiscoveryPlatform,
                        page: Int,
                    ): ExploreResult = ExploreResult(emptyList(), page = page, hasMore = false)
                }

            val loggedInFlow = MutableStateFlow(false)
            val vm = createSearchViewModel(searchRepo, observer, loggedInFlow)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.onAction(SearchAction.OnSearchChange("kotlin"))
                vm.onAction(SearchAction.OnSearchImeClick)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice !is GatewayAccessNotice.AuthRequired) delay(10L)
                }
                assertEquals(GatewayAccessNotice.AuthRequired, vm.state.value.accessNotice)

                // The sign-in screen covers Search, so the search waits until Search is back.
                vm.onSceneInvisible()
                isRefusing = false
                loggedInFlow.value = true
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice != null) delay(10L)
                }
                delay(80L)
                assertEquals(1, searchCalls.get())

                vm.onSceneVisible()
                withTimeout(5_000L) { vm.state.first { !it.isLoading && it.repositories.size == 1 } }
                assertEquals(2, searchCalls.get())

                isRefusing = true
                loggedInFlow.value = false
                vm.onAction(SearchAction.Retry)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice !is GatewayAccessNotice.AuthRequired) delay(10L)
                }

                isRefusing = false
                statusFlow.value = GatewayUiStatus(isAnonymousDirectRestricted = false)
                withTimeout(5_000L) { vm.state.first { !it.isLoading && it.repositories.size == 1 } }
                assertNull(vm.state.value.accessNotice)
                assertEquals(4, searchCalls.get())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun aFailedNextPageKeepsTheResultsShowsAnErrorAndLoadsOnRetry() =
        runBlocking {
            val requestedPages = CopyOnWriteArrayList<Int>()
            val retries = CopyOnWriteArrayList<Boolean>()
            val searchRepo =
                object : SearchRepository {
                    override fun searchRepositories(
                        query: String,
                        platform: DiscoveryPlatform,
                        language: ProgrammingLanguage,
                        sortBy: SortBy,
                        sortOrder: SortOrder,
                        page: Int,
                        source: SearchSource,
                    ): Flow<PaginatedDiscoveryRepositories> =
                        flow {
                            requestedPages += page
                            retries += currentCoroutineContext()[UserRetry] != null
                            when (requestedPages.size) {
                                2 -> {
                                    throw IOException("offline")
                                }

                                3 -> {
                                    throw GatewayAccessDeniedException(
                                        notice = GatewayAccessNotice.AuthRequired,
                                        failureCode = FailureCode.AuthRequired,
                                    )
                                }

                                else -> {
                                    emit(
                                        PaginatedDiscoveryRepositories(
                                            repos = listOf(sampleRepo(page.toLong())),
                                            hasMore = page == 1,
                                            nextPageIndex = page + 1,
                                        ),
                                    )
                                }
                            }
                        }

                    override suspend fun exploreFromGithub(
                        query: String,
                        platform: DiscoveryPlatform,
                        page: Int,
                    ): ExploreResult = ExploreResult(emptyList(), page = page, hasMore = false)
                }
            val observer =
                object : GatewayStatusObserver {
                    override val statusFlow: StateFlow<GatewayUiStatus> =
                        MutableStateFlow(GatewayUiStatus(isAnonymousDirectRestricted = true))
                }
            val vm = createSearchViewModel(searchRepo, observer)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.onAction(SearchAction.OnSearchChange("kotlin"))
                vm.onAction(SearchAction.OnSearchImeClick)
                withTimeout(5_000L) {
                    vm.state.first { !it.isLoading && !it.isLoadingMore && it.repositories.size == 1 }
                }

                vm.onAction(SearchAction.LoadMore)
                val failed = withTimeout(5_000L) { vm.state.first { it.errorMessage != null } }
                assertEquals(1, failed.repositories.size)
                assertTrue(failed.hasMorePages)

                vm.onAction(SearchAction.LoadMore)
                val refused = withTimeout(5_000L) { vm.state.first { it.accessNotice != null } }
                assertEquals(1, refused.repositories.size)
                assertTrue(refused.hasMorePages)
                assertNull(refused.errorMessage)

                vm.onAction(SearchAction.LoadMore)
                val loaded = withTimeout(5_000L) { vm.state.first { it.repositories.size == 2 } }
                assertNull(loaded.accessNotice)
                assertEquals(listOf(1, 2, 2, 2), requestedPages.toList())
                assertEquals(listOf(false, false, true, true), retries.toList())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun desktopSearchViewModelDefersBackgroundPlatformChangeUntilVisible() =
        runBlocking {
            val searchedPlatforms = CopyOnWriteArrayList<DiscoveryPlatform>()
            val searchRepo =
                object : SearchRepository {
                    override fun searchRepositories(
                        query: String,
                        platform: DiscoveryPlatform,
                        language: ProgrammingLanguage,
                        sortBy: SortBy,
                        sortOrder: SortOrder,
                        page: Int,
                        source: SearchSource,
                    ): Flow<PaginatedDiscoveryRepositories> =
                        flow {
                            searchedPlatforms += platform
                            emit(PaginatedDiscoveryRepositories(emptyList(), hasMore = false, nextPageIndex = 2))
                        }

                    override suspend fun exploreFromGithub(
                        query: String,
                        platform: DiscoveryPlatform,
                        page: Int,
                    ): ExploreResult = ExploreResult(emptyList(), page = page, hasMore = false)
                }

            val filterStore =
                object : BrowseFilterStore {
                    override val platform = MutableStateFlow(DiscoveryPlatform.All)
                    override val category = MutableStateFlow(FeedCategory.All)

                    override fun setPlatform(platform: DiscoveryPlatform) {
                        this.platform.value = platform
                    }

                    override fun setCategory(category: FeedCategory) {
                        this.category.value = category
                    }
                }
            val dirtySlots = mutableSetOf<SceneSlot>()
            val registry =
                object : SceneRegistry {
                    override fun enterVisible(ticket: SceneTicket) = Unit

                    override fun markInvisibleBackable(ticket: SceneTicket) = Unit

                    override fun park(ticket: SceneTicket) = Unit

                    override fun close(ticket: SceneTicket) = Unit

                    override fun stageOf(ticket: SceneTicket): SceneLifecycleStage = SceneLifecycleStage.Visible

                    override fun activeTicket(slot: SceneSlot): SceneTicket? = null

                    @Synchronized
                    override fun markDirty(slot: SceneSlot) {
                        dirtySlots += slot
                    }

                    @Synchronized
                    override fun consumeDirty(slot: SceneSlot): Boolean = dirtySlots.remove(slot)

                    @Synchronized
                    override fun isDirty(slot: SceneSlot): Boolean = slot in dirtySlots

                    override fun registerCancellation(
                        ticket: SceneTicket,
                        onCancel: () -> Unit,
                    ): SceneCancelRegistration = SceneCancelRegistration {}
                }
            val observer =
                object : GatewayStatusObserver {
                    override val statusFlow: StateFlow<GatewayUiStatus> = MutableStateFlow(GatewayUiStatus())
                }
            val vm =
                createSearchViewModel(
                    searchRepo = searchRepo,
                    observer = observer,
                    platform = Platform.WINDOWS,
                    filterStore = filterStore,
                    sceneRegistry = registry,
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.onSceneVisible()
                vm.onAction(SearchAction.OnSearchChange("komi"))
                vm.onAction(SearchAction.OnSearchImeClick)
                withTimeout(5_000L) {
                    while (searchedPlatforms.isEmpty()) delay(10L)
                }
                assertEquals(listOf(DiscoveryPlatform.All), searchedPlatforms.toList())

                vm.onSceneInvisible()
                filterStore.setPlatform(DiscoveryPlatform.Linux)
                delay(80L)
                assertEquals(1, searchedPlatforms.size, "Hidden Desktop Search tab must enqueue zero requests on filter switch")
                assertTrue(registry.isDirty(SceneSlot.SearchTab))

                vm.onSceneVisible()
                withTimeout(5_000L) {
                    while (searchedPlatforms.size < 2) delay(10L)
                }
                delay(40L)
                assertEquals(listOf(DiscoveryPlatform.All, DiscoveryPlatform.Linux), searchedPlatforms.toList())
                assertTrue(!registry.isDirty(SceneSlot.SearchTab))
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun interruptedInitialSearchResumesOnSceneVisibleWithoutPlatformChange() =
        runBlocking {
            val searchCalls = AtomicInteger(0)
            val firstSearchEntered = CompletableDeferred<Unit>()
            val firstSearchCancelled = CompletableDeferred<Boolean>()
            val searchRepo =
                object : SearchRepository {
                    override fun searchRepositories(
                        query: String,
                        platform: DiscoveryPlatform,
                        language: ProgrammingLanguage,
                        sortBy: SortBy,
                        sortOrder: SortOrder,
                        page: Int,
                        source: SearchSource,
                    ): Flow<PaginatedDiscoveryRepositories> =
                        flow {
                            if (searchCalls.incrementAndGet() == 1) {
                                firstSearchEntered.complete(Unit)
                                try {
                                    delay(60_000L)
                                } catch (e: CancellationException) {
                                    firstSearchCancelled.complete(true)
                                    throw e
                                }
                            } else {
                                emit(
                                    PaginatedDiscoveryRepositories(
                                        repos = listOf(sampleRepo(99L)),
                                        hasMore = false,
                                        nextPageIndex = 2,
                                    ),
                                )
                            }
                        }

                    override suspend fun exploreFromGithub(
                        query: String,
                        platform: DiscoveryPlatform,
                        page: Int,
                    ): ExploreResult = ExploreResult(emptyList(), page = page, hasMore = false)
                }

            val observer =
                object : GatewayStatusObserver {
                    override val statusFlow: StateFlow<GatewayUiStatus> = MutableStateFlow(GatewayUiStatus())
                }
            val vm = createSearchViewModel(searchRepo = searchRepo, observer = observer)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.onSceneVisible()
                vm.onAction(SearchAction.OnSearchChange("komi"))
                vm.onAction(SearchAction.OnSearchImeClick)
                withTimeout(5_000L) { firstSearchEntered.await() }

                vm.onSceneInvisible()
                assertTrue(withTimeout(5_000L) { firstSearchCancelled.await() })
                val paused = withTimeout(5_000L) { vm.state.first { !it.isLoading } }
                assertTrue(paused.repositories.isEmpty())

                // Return to Search tab without changing BrowseFilterStore.platform.
                vm.onSceneVisible()
                val recovered =
                    withTimeout(5_000L) {
                        vm.state.first { !it.isLoading && it.repositories.isNotEmpty() }
                    }
                assertEquals(2, searchCalls.get(), "Interrupted initial search must resume on visibility restore")
                assertEquals(
                    99L,
                    recovered.repositories
                        .single()
                        .repository.id,
                )
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun anInitialQueryIsThereFromTheStartAndSearchedOnceWithoutBeingRemembered() =
        runBlocking {
            val searchedQueries = CopyOnWriteArrayList<String>()
            val rememberedSearches = CopyOnWriteArrayList<String>()
            val searchRepo =
                object : SearchRepository {
                    override fun searchRepositories(
                        query: String,
                        platform: DiscoveryPlatform,
                        language: ProgrammingLanguage,
                        sortBy: SortBy,
                        sortOrder: SortOrder,
                        page: Int,
                        source: SearchSource,
                    ): Flow<PaginatedDiscoveryRepositories> =
                        flow {
                            searchedQueries += query
                            emit(
                                PaginatedDiscoveryRepositories(
                                    repos = listOf(sampleRepo(1L)),
                                    hasMore = false,
                                    nextPageIndex = 2,
                                ),
                            )
                        }

                    override suspend fun exploreFromGithub(
                        query: String,
                        platform: DiscoveryPlatform,
                        page: Int,
                    ): ExploreResult = ExploreResult(emptyList(), page = page, hasMore = false)
                }
            val observer =
                object : GatewayStatusObserver {
                    override val statusFlow: StateFlow<GatewayUiStatus> = MutableStateFlow(GatewayUiStatus())
                }
            val vm =
                createSearchViewModel(
                    searchRepo = searchRepo,
                    observer = observer,
                    initialQuery = "Organic Maps",
                    rememberedSearches = rememberedSearches,
                )
            val store = attachToStore(vm)
            assertEquals("Organic Maps", vm.state.value.query)
            vm.onSceneVisible()
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { vm.state.first { !it.isLoading && it.repositories.isNotEmpty() } }
                assertEquals(listOf("Organic Maps"), searchedQueries.toList())
                assertEquals(emptyList(), rememberedSearches.toList())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    private fun sampleRepo(id: Long) =
        GithubRepoSummary(
            id = id,
            name = "komi",
            fullName = "acme/komi",
            owner = GithubUser(1L, "acme", "https://example.invalid/a.png", "https://github.com/acme"),
            description = "demo",
            defaultBranch = "main",
            htmlUrl = "https://github.com/acme/komi",
            stargazersCount = 42,
            forksCount = 3,
            language = "Kotlin",
            topics = emptyList(),
            releasesUrl = "",
            updatedAt = "2026-01-01T00:00:00Z",
        )

    private fun createSearchViewModel(
        searchRepo: SearchRepository,
        observer: GatewayStatusObserver,
        loggedInFlow: MutableStateFlow<Boolean> = MutableStateFlow(false),
        platform: Platform = Platform.ANDROID,
        filterStore: BrowseFilterStore =
            object : BrowseFilterStore {
                override val platform = MutableStateFlow(DiscoveryPlatform.All)
                override val category = MutableStateFlow(FeedCategory.All)

                override fun setPlatform(platform: DiscoveryPlatform) {
                    this.platform.value = platform
                }

                override fun setCategory(category: FeedCategory) {
                    this.category.value = category
                }
            },
        sceneRegistry: SceneRegistry? = null,
        initialQuery: String? = null,
        rememberedSearches: MutableList<String> = mutableListOf(),
    ): SearchViewModel {
        val installedRepo =
            Proxy.newProxyInstance(
                InstalledAppsRepository::class.java.classLoader,
                arrayOf(InstalledAppsRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAllInstalledApps" -> flowOf(emptyList<InstalledApp>())
                    else -> null
                }
            } as InstalledAppsRepository

        val favRepo =
            Proxy.newProxyInstance(
                FavouritesRepository::class.java.classLoader,
                arrayOf(FavouritesRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAllFavorites" -> flowOf(emptyList<Any>())
                    else -> null
                }
            } as FavouritesRepository

        val starredRepo =
            Proxy.newProxyInstance(
                StarredRepository::class.java.classLoader,
                arrayOf(StarredRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAllStarred" -> flowOf(emptyList<Any>())
                    else -> null
                }
            } as StarredRepository

        val tweaksRepo =
            Proxy.newProxyInstance(
                TweaksRepository::class.java.classLoader,
                arrayOf(TweaksRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getRepoGridLayout" -> flowOf(false)
                    "getAutoDetectClipboardLinks" -> flowOf(false)
                    else -> emptyFlow<Any>()
                }
            } as TweaksRepository

        val seenRepo =
            Proxy.newProxyInstance(
                SeenReposRepository::class.java.classLoader,
                arrayOf(SeenReposRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAllSeenRepoIds" -> flowOf(emptySet<Long>())
                    else -> null
                }
            } as SeenReposRepository

        val hiddenRepo =
            Proxy.newProxyInstance(
                HiddenReposRepository::class.java.classLoader,
                arrayOf(HiddenReposRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAllHiddenRepoIds" -> flowOf(emptySet<Long>())
                    else -> null
                }
            } as HiddenReposRepository

        val historyRepo =
            object : SearchHistoryRepository {
                override fun getRecentSearches(): Flow<List<String>> = MutableStateFlow(emptyList())

                override suspend fun addSearch(query: String) {
                    rememberedSearches += query
                }

                override suspend fun removeSearch(query: String) = Unit

                override suspend fun clearAll() = Unit
            }

        val sessionRepo =
            object : UserSessionRepository {
                override fun isUserLoggedIn(): Flow<Boolean> = loggedInFlow

                override fun getUser(): Flow<UserProfile?> = MutableStateFlow(null)

                override suspend fun isCurrentlyUserLoggedIn(): Boolean = loggedInFlow.value

                override val lastKnownSession: SessionSnapshot? = null

                override suspend fun primeSession() = Unit

                override fun clearLastKnownSession() = Unit

                override val sessionExpiredEvent = MutableSharedFlow<Unit>()

                override suspend fun notifySessionExpired(tokenKey: String?) = Unit

                override suspend fun notifyRequestSucceeded(tokenKey: String?) = Unit

                override suspend fun logout() = Unit
            }

        val logger =
            object : KomiStoreLogger {
                override fun debug(message: String) = Unit

                override fun info(message: String) = Unit

                override fun warn(
                    message: String,
                    throwable: Throwable?,
                ) = Unit

                override fun error(
                    message: String,
                    throwable: Throwable?,
                ) = Unit
            }

        val packageMonitor =
            object : PackageMonitor {
                override suspend fun isPackageInstalled(packageName: String): Boolean = false

                override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? = null

                override suspend fun getAllInstalledPackageNames(): Set<String> = emptySet()

                override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

                override fun canEnumerateInstalledPackages(): Boolean = true
            }

        val shareManager =
            Proxy.newProxyInstance(
                ShareManager::class.java.classLoader,
                arrayOf(ShareManager::class.java),
            ) { _, _, _ -> Unit } as ShareManager

        val clipboardHelper =
            Proxy.newProxyInstance(
                ClipboardHelper::class.java.classLoader,
                arrayOf(ClipboardHelper::class.java),
            ) { _, _, _ -> null } as ClipboardHelper

        return SearchViewModel(
            searchRepository = searchRepo,
            installedAppsRepository = installedRepo,
            syncInstalledAppsUseCase = SyncInstalledAppsUseCase(packageMonitor, installedRepo, Platform.ANDROID, logger),
            favouritesRepository = favRepo,
            starredRepository = starredRepo,
            logger = logger,
            shareManager = shareManager,
            platform = platform,
            clipboardHelper = clipboardHelper,
            tweaksRepository = tweaksRepo,
            seenReposRepository = seenRepo,
            searchHistoryRepository = historyRepo,
            userSessionRepository = sessionRepo,
            hiddenReposRepository = hiddenRepo,
            browseFilterStore = filterStore,
            initialPlatform = DiscoveryPlatform.All,
            initialQuery = initialQuery,
            gatewayStatusObserver = observer,
            sceneRegistry = sceneRegistry,
        )
    }

    private fun attachToStore(vm: ViewModel): ViewModelStore {
        val store = ViewModelStore()
        val factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(
                    modelClass: KClass<T>,
                    extras: CreationExtras,
                ): T = vm as T
            }
        ViewModelProvider.create(store, factory)[vm::class]
        return store
    }
}
