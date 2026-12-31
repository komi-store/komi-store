package zed.rainxch.home.presentation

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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import zed.rainxch.home.domain.model.HomeCategory
import zed.rainxch.home.domain.model.TopicCategory
import zed.rainxch.home.domain.repository.HomeRepository
import zed.rainxch.home.presentation.categorylist.CategoryListAction
import zed.rainxch.home.presentation.categorylist.CategoryListViewModel
import zed.rainxch.home.presentation.model.ChartTab
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LongMethod")
class HomeAndCategoryConcurrencyNoticeTest {
    @Test
    fun homeViewModelSurfacesAuthRequiredAndCooldownNoticesAndAutoClearsOnGatewayStatusRecovery() =
        runBlocking {
            val statusFlow = MutableStateFlow(GatewayUiStatus(isAnonymousDirectRestricted = true))
            val observer =
                object : GatewayStatusObserver {
                    override val statusFlow: StateFlow<GatewayUiStatus> = statusFlow
                }

            var responseMode = "auth"
            val homeRepo =
                object : HomeRepository {
                    override fun getTrendingRepositories(
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> =
                        flow {
                            when (responseMode) {
                                "auth" -> {
                                    throw GatewayAccessDeniedException(
                                        notice = GatewayAccessNotice.AuthRequired,
                                        failureCode = FailureCode.AuthRequired,
                                    )
                                }

                                "cooldown" -> {
                                    throw GatewayAccessDeniedException(
                                        notice = GatewayAccessNotice.CooldownActive(remainingMs = 8_000L),
                                        failureCode = FailureCode.CooldownActive,
                                    )
                                }

                                else -> {
                                    emit(
                                        PaginatedDiscoveryRepositories(
                                            repos = listOf(sampleRepo(99L)),
                                            hasMore = false,
                                            nextPageIndex = 2,
                                        ),
                                    )
                                }
                            }
                        }

                    override fun getHotReleaseRepositories(
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override fun getMostPopular(
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override fun searchByTopic(
                        searchKeywords: String,
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override fun getTopicRepositories(
                        topic: TopicCategory,
                        platforms: Set<DiscoveryPlatform>,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override suspend fun getRepositoryById(id: Long): GithubRepoSummary? = null
                }

            val loggedInFlow = MutableStateFlow(false)
            val vm = createHomeViewModel(homeRepo, observer, loggedInFlow)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice !is GatewayAccessNotice.AuthRequired) delay(10L)
                }
                assertEquals(GatewayAccessNotice.AuthRequired, vm.state.value.accessNotice)

                loggedInFlow.value = true
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice != null) delay(10L)
                }
                assertNull(vm.state.value.accessNotice)

                loggedInFlow.value = false
                vm.onAction(HomeAction.OnRetry)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice !is GatewayAccessNotice.AuthRequired) delay(10L)
                }

                statusFlow.value = GatewayUiStatus(isAnonymousDirectRestricted = false)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice != null) delay(10L)
                }
                assertNull(vm.state.value.accessNotice)

                responseMode = "cooldown"
                statusFlow.value = GatewayUiStatus(activeCooldowns = 1)
                vm.onAction(HomeAction.OnRetry)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice !is GatewayAccessNotice.CooldownActive) delay(10L)
                }
                val cooldown = assertIs<GatewayAccessNotice.CooldownActive>(vm.state.value.accessNotice)
                assertEquals(8_000L, cooldown.remainingMs)

                responseMode = "success"
                statusFlow.value = GatewayUiStatus(activeCooldowns = 0)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice != null ||
                        vm.state.value.repos
                            .isEmpty()
                    ) {
                        delay(10L)
                    }
                }
                assertNull(vm.state.value.accessNotice)
                assertEquals(1, vm.state.value.repos.size)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun categoryListRefreshReplacesActiveLoadWithForceRefreshAndLoadMoreIsSingleFlight() =
        runBlocking {
            val firstStarted = CompletableDeferred<Unit>()
            val firstCancelled = CompletableDeferred<Boolean>()
            val forceFlags = CopyOnWriteArrayList<Boolean>()
            val page2Calls = AtomicInteger(0)
            val page2Entered = CompletableDeferred<Unit>()
            val releasePage2 = CompletableDeferred<Unit>()

            val homeRepo =
                object : HomeRepository {
                    override fun getTrendingRepositories(
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> =
                        flow {
                            forceFlags += forceRefresh
                            when {
                                !forceRefresh && page == 1 -> {
                                    firstStarted.complete(Unit)
                                    try {
                                        delay(60_000L)
                                    } catch (e: CancellationException) {
                                        firstCancelled.complete(true)
                                        throw e
                                    }
                                }

                                forceRefresh && page == 1 -> {
                                    emit(
                                        PaginatedDiscoveryRepositories(
                                            repos = listOf(sampleRepo(1L)),
                                            hasMore = true,
                                            nextPageIndex = 2,
                                        ),
                                    )
                                }

                                else -> {
                                    page2Calls.incrementAndGet()
                                    page2Entered.complete(Unit)
                                    releasePage2.await()
                                    emit(
                                        PaginatedDiscoveryRepositories(
                                            repos = listOf(sampleRepo(2L)),
                                            hasMore = false,
                                            nextPageIndex = 3,
                                        ),
                                    )
                                }
                            }
                        }

                    override fun getHotReleaseRepositories(
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override fun getMostPopular(
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override fun searchByTopic(
                        searchKeywords: String,
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override fun getTopicRepositories(
                        topic: TopicCategory,
                        platforms: Set<DiscoveryPlatform>,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override suspend fun getRepositoryById(id: Long): GithubRepoSummary? = null
                }

            val tweaksRepo =
                Proxy.newProxyInstance(
                    TweaksRepository::class.java.classLoader,
                    arrayOf(TweaksRepository::class.java),
                ) { _, method, _ ->
                    when (method.name) {
                        "getRepoGridLayout" -> flowOf(false)
                        "getDiscoveryPlatforms" -> flowOf(setOf(DiscoveryPlatform.All))
                        else -> emptyFlow<Any>()
                    }
                } as TweaksRepository

            val vm = CategoryListViewModel(HomeCategory.TRENDING, homeRepo, tweaksRepo)
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) { firstStarted.await() }
                vm.onAction(CategoryListAction.OnRefresh)

                assertTrue(withTimeout(5_000L) { firstCancelled.await() })
                withTimeout(5_000L) {
                    while (vm.state.value.isLoading || vm.state.value.cards.size != 1) delay(10L)
                }
                assertTrue(forceFlags.contains(true))

                vm.onAction(CategoryListAction.OnLoadMore)
                withTimeout(5_000L) { page2Entered.await() }
                vm.onAction(CategoryListAction.OnLoadMore)
                vm.onAction(CategoryListAction.OnLoadMore)
                delay(30L)
                assertEquals(1, page2Calls.get(), "CategoryList OnLoadMore must be single-flight")

                releasePage2.complete(Unit)
                withTimeout(5_000L) {
                    while (vm.state.value.isLoadingMore || vm.state.value.cards.size != 2) delay(10L)
                }
            } finally {
                store.clear()
            }
        }

    @Test
    fun homeViewModelDefersBackgroundPlatformChangeUntilVisible() =
        runBlocking {
            val requestedPlatforms = CopyOnWriteArrayList<Set<DiscoveryPlatform>>()
            val homeRepo =
                object : HomeRepository {
                    override fun getTrendingRepositories(
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> =
                        flow {
                            requestedPlatforms += platforms
                            emit(
                                PaginatedDiscoveryRepositories(
                                    repos = listOf(sampleRepo(1L)),
                                    hasMore = false,
                                    nextPageIndex = 2,
                                ),
                            )
                        }

                    override fun getHotReleaseRepositories(
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override fun getMostPopular(
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override fun searchByTopic(
                        searchKeywords: String,
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override fun getTopicRepositories(
                        topic: TopicCategory,
                        platforms: Set<DiscoveryPlatform>,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override suspend fun getRepositoryById(id: Long): GithubRepoSummary? = null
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
                createHomeViewModel(
                    homeRepo = homeRepo,
                    observer = observer,
                    filterStore = filterStore,
                    sceneRegistry = registry,
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.onSceneVisible()
                withTimeout(5_000L) {
                    while (requestedPlatforms.isEmpty()) delay(10L)
                }
                assertEquals(listOf(emptySet()), requestedPlatforms.toList())

                vm.onSceneInvisible()
                filterStore.setPlatform(DiscoveryPlatform.Windows)
                withTimeout(5_000L) {
                    while (!registry.isDirty(SceneSlot.ChartsTab)) delay(10L)
                }
                delay(80L)
                assertEquals(1, requestedPlatforms.size, "Hidden Home tab must enqueue zero network requests on filter switch")
                assertTrue(registry.isDirty(SceneSlot.ChartsTab))

                vm.onSceneVisible()
                withTimeout(5_000L) {
                    while (requestedPlatforms.size < 2) delay(10L)
                }
                delay(40L)
                assertEquals(
                    listOf(emptySet(), setOf(DiscoveryPlatform.Windows)),
                    requestedPlatforms.toList(),
                )
                assertTrue(!registry.isDirty(SceneSlot.ChartsTab))
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun aFailedNextPageShowsAnErrorOnItsChartOnlyAndLoadsOnRetry() =
        runBlocking {
            val trendingPages = CopyOnWriteArrayList<Int>()
            val retries = CopyOnWriteArrayList<Boolean>()
            val homeRepo =
                object : HomeRepository {
                    override fun getTrendingRepositories(
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> =
                        flow {
                            trendingPages += page
                            retries += currentCoroutineContext()[UserRetry] != null
                            if (trendingPages.size == 2 || trendingPages.size == 4) throw IOException("offline")
                            emit(
                                PaginatedDiscoveryRepositories(
                                    repos = listOf(sampleRepo(page.toLong())),
                                    hasMore = true,
                                    nextPageIndex = page + 1,
                                ),
                            )
                        }

                    override fun getHotReleaseRepositories(
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> =
                        flowOf(
                            PaginatedDiscoveryRepositories(
                                repos = listOf(sampleRepo(50L)),
                                hasMore = true,
                                nextPageIndex = 2,
                            ),
                        )

                    override fun getMostPopular(
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override fun searchByTopic(
                        searchKeywords: String,
                        platforms: Set<DiscoveryPlatform>,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override fun getTopicRepositories(
                        topic: TopicCategory,
                        platforms: Set<DiscoveryPlatform>,
                        forceRefresh: Boolean,
                    ): Flow<PaginatedDiscoveryRepositories> = emptyFlow()

                    override suspend fun getRepositoryById(id: Long): GithubRepoSummary? = null
                }
            val observer =
                object : GatewayStatusObserver {
                    override val statusFlow: StateFlow<GatewayUiStatus> = MutableStateFlow(GatewayUiStatus())
                }
            val vm = createHomeViewModel(homeRepo, observer)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }

            suspend fun awaitCards(vararg ids: Long) =
                withTimeout(5_000L) {
                    while (vm.state.value.isLoading ||
                        vm.state.value.isLoadingMore ||
                        vm.state.value.repos
                            .map { it.id } != ids.toList()
                    ) {
                        delay(10L)
                    }
                }
            try {
                awaitCards(1L)
                vm.onAction(HomeAction.OnChartSelected(ChartTab.Releases))
                awaitCards(50L)
                vm.onAction(HomeAction.OnChartSelected(ChartTab.Trending))
                awaitCards(1L)

                vm.onAction(HomeAction.OnLoadMore)
                withTimeout(5_000L) {
                    while (vm.state.value.errorMessage == null) delay(10L)
                }
                awaitCards(1L)
                assertTrue(vm.state.value.hasMore)

                vm.onAction(HomeAction.OnChartSelected(ChartTab.Releases))
                awaitCards(50L)
                assertNull(vm.state.value.errorMessage)

                vm.onAction(HomeAction.OnChartSelected(ChartTab.Trending))
                vm.onAction(HomeAction.OnLoadMore)
                awaitCards(1L, 2L)
                assertNull(vm.state.value.errorMessage)

                vm.onAction(HomeAction.OnLoadMore)
                withTimeout(5_000L) {
                    while (vm.state.value.errorMessage == null) delay(10L)
                }
                vm.onAction(HomeAction.OnLoadMore)
                awaitCards(1L, 2L, 3L)
                assertEquals(listOf(1, 2, 2, 3, 3), trendingPages.toList())
                assertEquals(listOf(false, false, false, false, true), retries.toList())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    private fun createHomeViewModel(
        homeRepo: HomeRepository,
        observer: GatewayStatusObserver,
        loggedInFlow: MutableStateFlow<Boolean> = MutableStateFlow(false),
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
    ): HomeViewModel {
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

        return HomeViewModel(
            homeRepository = homeRepo,
            installedAppsRepository = installedRepo,
            syncInstalledAppsUseCase = SyncInstalledAppsUseCase(packageMonitor, installedRepo, Platform.ANDROID, logger),
            favouritesRepository = favRepo,
            starredRepository = starredRepo,
            tweaksRepository = tweaksRepo,
            seenReposRepository = seenRepo,
            hiddenReposRepository = hiddenRepo,
            userSessionRepository = sessionRepo,
            browseFilterStore = filterStore,
            logger = logger,
            shareManager = shareManager,
            gatewayStatusObserver = observer,
            sceneRegistry = sceneRegistry,
        )
    }

    private fun sampleRepo(id: Long): GithubRepoSummary =
        GithubRepoSummary(
            id = id,
            name = "repo-$id",
            fullName = "acme/repo-$id",
            owner = GithubUser(id = 1L, login = "acme", avatarUrl = "https://example.invalid/a.png", htmlUrl = "https://github.com/acme"),
            description = "demo",
            defaultBranch = "main",
            htmlUrl = "https://github.com/acme/repo-$id",
            stargazersCount = 10,
            forksCount = 1,
            language = "Kotlin",
            topics = emptyList(),
            releasesUrl = "",
            updatedAt = "2026-01-01T00:00:00Z",
        )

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
