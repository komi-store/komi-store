package zed.rainxch.feed.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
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
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.repository.FeedCategory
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
import zed.rainxch.feed.domain.model.FeedPage
import zed.rainxch.feed.domain.repository.FeedRepository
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
class BackgroundTabDirtyDeferralTest {
    private class FakeSceneRegistry : SceneRegistry {
        private val stages = mutableMapOf<SceneTicket, SceneLifecycleStage>()
        private val dirty = mutableSetOf<SceneSlot>()
        private val callbacks = mutableMapOf<SceneTicket, MutableList<() -> Unit>>()

        @Synchronized
        override fun enterVisible(ticket: SceneTicket) {
            stages[ticket] = SceneLifecycleStage.Visible
        }

        @Synchronized
        override fun markInvisibleBackable(ticket: SceneTicket) {
            stages[ticket] = SceneLifecycleStage.InvisibleBackable
        }

        @Synchronized
        override fun park(ticket: SceneTicket) {
            stages[ticket] = SceneLifecycleStage.Parked
            callbacks.remove(ticket)?.forEach { it() }
        }

        @Synchronized
        override fun close(ticket: SceneTicket) {
            stages[ticket] = SceneLifecycleStage.Closed
            callbacks.remove(ticket)?.forEach { it() }
        }

        @Synchronized
        override fun stageOf(ticket: SceneTicket): SceneLifecycleStage = stages[ticket] ?: SceneLifecycleStage.Closed

        @Synchronized
        override fun activeTicket(slot: SceneSlot): SceneTicket? =
            stages.entries.firstOrNull { (t, s) -> t.slot == slot && s != SceneLifecycleStage.Closed }?.key

        @Synchronized
        override fun markDirty(slot: SceneSlot) {
            dirty += slot
        }

        @Synchronized
        override fun consumeDirty(slot: SceneSlot): Boolean = dirty.remove(slot)

        @Synchronized
        override fun isDirty(slot: SceneSlot): Boolean = slot in dirty

        @Synchronized
        override fun registerCancellation(
            ticket: SceneTicket,
            onCancel: () -> Unit,
        ): SceneCancelRegistration {
            callbacks.getOrPut(ticket) { mutableListOf() }.add(onCancel)
            return SceneCancelRegistration {
                synchronized(this) {
                    callbacks[ticket]?.remove(onCancel)
                }
            }
        }
    }

    @Test
    fun feedViewModelDefersBackgroundPlatformChangeUntilSceneBecomesVisible() =
        runBlocking {
            val requestedPlatforms = CopyOnWriteArrayList<DiscoveryPlatform>()
            val feedRepo =
                object : FeedRepository {
                    override suspend fun getFeed(
                        platform: DiscoveryPlatform,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Result<FeedPage> {
                        requestedPlatforms += platform
                        return Result.success(FeedPage(items = emptyList(), page = page, hasMore = false, rotation = "r1"))
                    }

                    override suspend fun markShown(repoIds: List<Long>) = Unit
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
            val registry = FakeSceneRegistry()
            val vm = createFeedViewModel(feedRepo, filterStore, registry)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.onSceneVisible()
                withTimeout(5_000L) {
                    while (requestedPlatforms.isEmpty()) delay(10L)
                }
                assertEquals(listOf(DiscoveryPlatform.All), requestedPlatforms.toList())

                vm.onSceneInvisible()
                filterStore.setPlatform(DiscoveryPlatform.Linux)
                delay(80L)
                assertEquals(1, requestedPlatforms.size, "Hidden Explore tab must enqueue zero network requests on filter switch")
                assertTrue(registry.isDirty(SceneSlot.ExploreTab), "Hidden Explore tab must mark ExploreTab slot dirty")

                filterStore.setPlatform(DiscoveryPlatform.Macos)
                delay(80L)
                assertEquals(1, requestedPlatforms.size, "Repeated background filter changes must still enqueue zero requests")

                vm.onSceneVisible()
                withTimeout(5_000L) {
                    while (requestedPlatforms.size < 2) delay(10L)
                }
                delay(50L)
                assertEquals(listOf(DiscoveryPlatform.All, DiscoveryPlatform.Macos), requestedPlatforms.toList())
                assertTrue(!registry.isDirty(SceneSlot.ExploreTab), "Dirty marker must be consumed on visibility restore")
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun feedViewModelShowsCooldownNoticeAndAutoReloadsOnlyWhenEmpty() =
        runBlocking {
            val statusFlow = MutableStateFlow(GatewayUiStatus(activeCooldowns = 1, networkGeneration = 1L))
            val observer =
                object : GatewayStatusObserver {
                    override val statusFlow = statusFlow
                }
            val fetchCalls = AtomicInteger(0)
            val sampleRepo =
                GithubRepoSummary(
                    id = 101L,
                    name = "komi-app",
                    fullName = "acme/komi-app",
                    owner =
                        GithubUser(
                            id = 1L,
                            login = "acme",
                            avatarUrl = "https://example.invalid/a.png",
                            htmlUrl = "https://github.com/acme",
                        ),
                    description = "Sample app",
                    defaultBranch = "main",
                    htmlUrl = "https://github.com/acme/komi-app",
                    stargazersCount = 10,
                    forksCount = 1,
                    language = "Kotlin",
                    topics = emptyList(),
                    releasesUrl = "https://api.github.com/repos/acme/komi-app/releases",
                    updatedAt = "2026-01-01T00:00:00Z",
                )
            val feedRepo =
                object : FeedRepository {
                    override suspend fun getFeed(
                        platform: DiscoveryPlatform,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Result<FeedPage> =
                        when (fetchCalls.incrementAndGet()) {
                            1, 3 -> {
                                Result.failure(
                                    GatewayAccessDeniedException(
                                        notice = GatewayAccessNotice.CooldownActive(remainingMs = 60_000L),
                                        failureCode = FailureCode.CooldownActive,
                                    ),
                                )
                            }

                            else -> {
                                Result.success(
                                    FeedPage(items = listOf(sampleRepo), page = page, hasMore = false, rotation = "r1"),
                                )
                            }
                        }

                    override suspend fun markShown(repoIds: List<Long>) = Unit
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
            val vm = createFeedViewModel(feedRepo, filterStore, FakeSceneRegistry(), gatewayStatusObserver = observer)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.onSceneVisible()
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice !is GatewayAccessNotice.CooldownActive) delay(10L)
                }
                assertEquals(1, fetchCalls.get())

                statusFlow.value = GatewayUiStatus(activeCooldowns = 0, networkGeneration = 2L)
                withTimeout(5_000L) {
                    while (vm.state.value.repos.size != 1 || vm.state.value.accessNotice != null) delay(10L)
                }
                assertEquals(2, fetchCalls.get(), "Empty feed must auto-reload once cooldown clears")

                statusFlow.value = GatewayUiStatus(activeCooldowns = 1, networkGeneration = 2L)
                vm.onAction(FeedAction.OnRefresh)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice !is GatewayAccessNotice.CooldownActive) delay(10L)
                }
                assertEquals(3, fetchCalls.get())

                statusFlow.value = GatewayUiStatus(activeCooldowns = 0, networkGeneration = 3L)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice != null) delay(10L)
                }
                delay(80L)
                assertNull(vm.state.value.accessNotice)
                assertEquals(3, fetchCalls.get(), "Non-empty feed must clear banner without forced auto-reload")
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun leavingWhileThePlatformChangeLoadsReloadsOnReturn() =
        runBlocking {
            val requestedPlatforms = CopyOnWriteArrayList<DiscoveryPlatform>()
            val feedRepo =
                object : FeedRepository {
                    override suspend fun getFeed(
                        platform: DiscoveryPlatform,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Result<FeedPage> {
                        requestedPlatforms += platform
                        if (requestedPlatforms.size == 2) delay(60_000L)
                        return Result.success(FeedPage(items = listOf(repo(1L)), page = page, hasMore = false, rotation = "r1"))
                    }

                    override suspend fun markShown(repoIds: List<Long>) = Unit
                }
            val filterStore = InMemoryFilterStore()
            val vm = createFeedViewModel(feedRepo, filterStore, FakeSceneRegistry())
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.onSceneVisible()
                withTimeout(5_000L) {
                    while (vm.state.value.isLoading || vm.state.value.repos.size != 1) delay(10L)
                }

                filterStore.setPlatform(DiscoveryPlatform.Linux)
                withTimeout(5_000L) {
                    while (requestedPlatforms.size < 2) delay(10L)
                }
                // The request can arrive before the page has noted that it is loading.
                delay(80L)
                vm.onSceneInvisible()
                assertTrue(
                    vm.state.value.repos
                        .isEmpty(),
                )

                vm.onSceneVisible()
                withTimeout(5_000L) {
                    while (vm.state.value.repos.size != 1) delay(10L)
                }
                assertEquals(
                    listOf(DiscoveryPlatform.All, DiscoveryPlatform.Linux, DiscoveryPlatform.Linux),
                    requestedPlatforms.toList(),
                )
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun aFailedNextPageKeepsTheCardsShowsAnErrorAndLoadsOnRetry() =
        runBlocking {
            val requestedPages = CopyOnWriteArrayList<Int>()
            val retries = CopyOnWriteArrayList<Boolean>()
            val feedRepo =
                object : FeedRepository {
                    override suspend fun getFeed(
                        platform: DiscoveryPlatform,
                        page: Int,
                        forceRefresh: Boolean,
                    ): Result<FeedPage> {
                        requestedPages += page
                        retries += currentCoroutineContext()[UserRetry] != null
                        if (requestedPages.size == 2) return Result.failure(IOException("offline"))
                        return Result.success(
                            FeedPage(items = listOf(repo(page.toLong())), page = page, hasMore = page == 1, rotation = "r1"),
                        )
                    }

                    override suspend fun markShown(repoIds: List<Long>) = Unit
                }
            val vm = createFeedViewModel(feedRepo, InMemoryFilterStore(), FakeSceneRegistry())
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.onSceneVisible()
                withTimeout(5_000L) {
                    while (vm.state.value.isLoading || vm.state.value.repos.size != 1) delay(10L)
                }

                vm.onAction(FeedAction.OnLoadMore)
                withTimeout(5_000L) {
                    while (vm.state.value.errorMessage == null) delay(10L)
                }
                assertEquals(1, vm.state.value.repos.size)
                assertTrue(vm.state.value.hasMore)
                assertTrue(!vm.state.value.isLoadingMore)

                vm.onAction(FeedAction.OnLoadMore)
                withTimeout(5_000L) {
                    while (vm.state.value.repos.size != 2) delay(10L)
                }
                assertNull(vm.state.value.errorMessage)
                assertEquals(listOf(1, 2, 2), requestedPages.toList())
                assertEquals(listOf(false, false, true), retries.toList())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    private class InMemoryFilterStore : BrowseFilterStore {
        override val platform = MutableStateFlow(DiscoveryPlatform.All)
        override val category = MutableStateFlow(FeedCategory.All)

        override fun setPlatform(platform: DiscoveryPlatform) {
            this.platform.value = platform
        }

        override fun setCategory(category: FeedCategory) {
            this.category.value = category
        }
    }

    private fun repo(id: Long) =
        GithubRepoSummary(
            id = id,
            name = "app-$id",
            fullName = "acme/app-$id",
            owner =
                GithubUser(
                    id = 1L,
                    login = "acme",
                    avatarUrl = "https://example.invalid/a.png",
                    htmlUrl = "https://github.com/acme",
                ),
            description = "Sample app",
            defaultBranch = "main",
            htmlUrl = "https://github.com/acme/app-$id",
            stargazersCount = 10,
            forksCount = 1,
            language = "Kotlin",
            topics = emptyList(),
            releasesUrl = "https://api.github.com/repos/acme/app-$id/releases",
            updatedAt = "2026-01-01T00:00:00Z",
        )

    private fun createFeedViewModel(
        feedRepo: FeedRepository,
        filterStore: BrowseFilterStore,
        sceneRegistry: SceneRegistry,
        gatewayStatusObserver: GatewayStatusObserver? = null,
    ): FeedViewModel {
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
        val tweaksRepo =
            Proxy.newProxyInstance(
                TweaksRepository::class.java.classLoader,
                arrayOf(TweaksRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getRepoGridLayout" -> flowOf(false)
                    "getHideSeenEnabled" -> flowOf(false)
                    else -> emptyFlow<Any>()
                }
            } as TweaksRepository
        val sessionRepo =
            object : UserSessionRepository {
                override fun isUserLoggedIn(): Flow<Boolean> = MutableStateFlow(false)

                override fun getUser(): Flow<UserProfile?> = MutableStateFlow(null)

                override suspend fun isCurrentlyUserLoggedIn(): Boolean = false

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
        val shareManager =
            Proxy.newProxyInstance(
                ShareManager::class.java.classLoader,
                arrayOf(ShareManager::class.java),
            ) { _, _, _ -> Unit } as ShareManager

        return FeedViewModel(
            feedRepository = feedRepo,
            installedAppsRepository = installedRepo,
            favouritesRepository = favRepo,
            starredRepository = starredRepo,
            seenReposRepository = seenRepo,
            hiddenReposRepository = hiddenRepo,
            userSessionRepository = sessionRepo,
            tweaksRepository = tweaksRepo,
            browseFilterStore = filterStore,
            logger = logger,
            shareManager = shareManager,
            gatewayStatusObserver = gatewayStatusObserver,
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
