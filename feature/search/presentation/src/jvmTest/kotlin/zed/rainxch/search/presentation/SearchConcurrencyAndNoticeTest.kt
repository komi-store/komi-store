package zed.rainxch.search.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import zed.rainxch.core.domain.helpers.ClipboardHelper
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.UserProfile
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
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import zed.rainxch.domain.model.ExploreResult
import zed.rainxch.domain.model.ProgrammingLanguage
import zed.rainxch.domain.model.SearchSource
import zed.rainxch.domain.model.SortBy
import zed.rainxch.domain.model.SortOrder
import zed.rainxch.domain.repository.SearchHistoryRepository
import zed.rainxch.domain.repository.SearchRepository
import java.lang.reflect.Proxy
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
    fun searchViewModelSurfacesGatewayAccessNoticeAndAutoClearsOnRecovery() =
        runBlocking {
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
                            throw GatewayAccessDeniedException(
                                notice = GatewayAccessNotice.AuthRequired,
                                failureCode = FailureCode.AuthRequired,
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

                loggedInFlow.value = true
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice != null) delay(10L)
                }
                assertNull(vm.state.value.accessNotice)

                loggedInFlow.value = false
                vm.onAction(SearchAction.Retry)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice !is GatewayAccessNotice.AuthRequired) delay(10L)
                }

                statusFlow.value = GatewayUiStatus(isAnonymousDirectRestricted = false)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice != null) delay(10L)
                }
                assertNull(vm.state.value.accessNotice)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    private fun createSearchViewModel(
        searchRepo: SearchRepository,
        observer: GatewayStatusObserver,
        loggedInFlow: MutableStateFlow<Boolean> = MutableStateFlow(false),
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

                override suspend fun addSearch(query: String) = Unit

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
            platform = Platform.ANDROID,
            clipboardHelper = clipboardHelper,
            tweaksRepository = tweaksRepo,
            seenReposRepository = seenRepo,
            searchHistoryRepository = historyRepo,
            userSessionRepository = sessionRepo,
            hiddenReposRepository = hiddenRepo,
            browseFilterStore = filterStore,
            initialPlatform = DiscoveryPlatform.All,
            gatewayStatusObserver = observer,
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
