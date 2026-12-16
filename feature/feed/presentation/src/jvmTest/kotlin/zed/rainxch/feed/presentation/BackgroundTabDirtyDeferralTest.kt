package zed.rainxch.feed.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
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
import zed.rainxch.core.domain.scheduling.SceneCancelRegistration
import zed.rainxch.core.domain.scheduling.SceneLifecycleStage
import zed.rainxch.core.domain.scheduling.SceneRegistry
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.feed.domain.model.FeedPage
import zed.rainxch.feed.domain.repository.FeedRepository
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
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

    private fun createFeedViewModel(
        feedRepo: FeedRepository,
        filterStore: BrowseFilterStore,
        sceneRegistry: SceneRegistry,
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
