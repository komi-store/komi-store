package zed.rainxch.devprofile.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.GatewayStatusObserver
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.core.domain.scheduling.SceneCancelRegistration
import zed.rainxch.core.domain.scheduling.SceneLifecycleStage
import zed.rainxch.core.domain.scheduling.SceneRegistry
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.devprofile.domain.model.ContributionCalendar
import zed.rainxch.devprofile.domain.model.DeveloperProfile
import zed.rainxch.devprofile.domain.model.DeveloperRepositories
import zed.rainxch.devprofile.domain.model.DeveloperRepository
import zed.rainxch.devprofile.domain.repository.DeveloperProfileRepository
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeveloperProfileConcurrencyTest {
    @Test
    fun retryWhileLoadActiveJoinsSingleFlightWithoutDuplicateProfileFetch() =
        runBlocking {
            withContext(Dispatchers.Main) {}
            val profileCalls = AtomicInteger(0)
            val profileEntered = CompletableDeferred<Unit>()
            val releaseProfile = CompletableDeferred<Unit>()

            val repo =
                object : DeveloperProfileRepository {
                    override suspend fun getDeveloperProfile(username: String): Result<DeveloperProfile> {
                        val call = profileCalls.incrementAndGet()
                        if (call == 1) {
                            profileEntered.complete(Unit)
                            releaseProfile.await()
                        }
                        return Result.success(
                            DeveloperProfile(
                                login = username,
                                name = "Alice",
                                avatarUrl = "https://example.invalid/a.png",
                                bio = null,
                                company = null,
                                location = null,
                                email = null,
                                blog = null,
                                twitterUsername = null,
                                publicRepos = 2,
                                publicGists = 0,
                                followers = 10,
                                following = 1,
                                createdAt = "2020-01-01T00:00:00Z",
                                updatedAt = "2026-01-01T00:00:00Z",
                                htmlUrl = "https://github.com/$username",
                                userType = "Organization",
                            ),
                        )
                    }

                    override suspend fun getDeveloperRepositories(username: String): Result<DeveloperRepositories> =
                        Result.success(DeveloperRepositories(emptyList()))

                    override suspend fun getContributionCalendar(username: String): Result<ContributionCalendar> =
                        Result.failure(UnsupportedOperationException())
                }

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

            val vm = DeveloperProfileViewModel("acme", repo, favRepo)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { profileEntered.await() }
                vm.onAction(DeveloperProfileAction.OnRetry)
                vm.onAction(DeveloperProfileAction.OnRetry)
                delay(30L)
                assertEquals(1, profileCalls.get(), "Retry while loadJob is active must join single-flight")

                releaseProfile.complete(Unit)
                withTimeout(5_000L) {
                    while (vm.state.value.isLoading || vm.state.value.isLoadingRepos) delay(10L)
                }
                assertEquals(
                    "acme",
                    vm.state.value.profile
                        ?.login,
                )
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun onSceneParkedCancelsActiveBatchScanAndOnSceneVisibleResumesCleanly() =
        runBlocking {
            withContext(Dispatchers.Main) {}
            val repoScanCalls = AtomicInteger(0)
            val firstScanEntered = CompletableDeferred<Unit>()
            val firstScanCancelled = CompletableDeferred<Boolean>()
            val secondScanDone = CompletableDeferred<Unit>()

            val repo =
                object : DeveloperProfileRepository {
                    override suspend fun getDeveloperProfile(username: String): Result<DeveloperProfile> =
                        Result.success(
                            DeveloperProfile(
                                login = username,
                                name = "Alice",
                                avatarUrl = "https://example.invalid/a.png",
                                bio = null,
                                company = null,
                                location = null,
                                email = null,
                                blog = null,
                                twitterUsername = null,
                                publicRepos = 4,
                                publicGists = 0,
                                followers = 10,
                                following = 1,
                                createdAt = "2020-01-01T00:00:00Z",
                                updatedAt = "2026-01-01T00:00:00Z",
                                htmlUrl = "https://github.com/$username",
                                userType = "User",
                            ),
                        )

                    override suspend fun getDeveloperRepositories(username: String): Result<DeveloperRepositories> {
                        val call = repoScanCalls.incrementAndGet()
                        if (call == 1) {
                            firstScanEntered.complete(Unit)
                            try {
                                delay(60_000L)
                            } catch (e: CancellationException) {
                                firstScanCancelled.complete(true)
                                throw e
                            }
                        }
                        secondScanDone.complete(Unit)
                        return Result.success(DeveloperRepositories(emptyList()))
                    }

                    override suspend fun getContributionCalendar(username: String): Result<ContributionCalendar> =
                        Result.failure(UnsupportedOperationException())
                }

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

            var parkedCount = 0
            val registry =
                object : SceneRegistry {
                    override fun enterVisible(ticket: SceneTicket) = Unit

                    override fun markInvisibleBackable(ticket: SceneTicket) = Unit

                    override fun park(ticket: SceneTicket) {
                        parkedCount += 1
                    }

                    override fun close(ticket: SceneTicket) = Unit

                    override fun stageOf(ticket: SceneTicket): SceneLifecycleStage = SceneLifecycleStage.Visible

                    override fun activeTicket(slot: SceneSlot): SceneTicket? = null

                    override fun markDirty(slot: SceneSlot) = Unit

                    override fun consumeDirty(slot: SceneSlot): Boolean = false

                    override fun isDirty(slot: SceneSlot): Boolean = false

                    override fun registerCancellation(
                        ticket: SceneTicket,
                        onCancel: () -> Unit,
                    ): SceneCancelRegistration = SceneCancelRegistration {}
                }

            val vm = DeveloperProfileViewModel("acme", repo, favRepo, registry)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.onSceneVisible()
                withTimeout(5_000L) { firstScanEntered.await() }

                vm.onSceneParked()
                assertTrue(withTimeout(5_000L) { firstScanCancelled.await() })
                assertEquals(1, parkedCount)

                vm.onSceneVisible()
                withTimeout(5_000L) { secondScanDone.await() }
                withTimeout(5_000L) {
                    while (vm.state.value.isLoading || vm.state.value.isLoadingRepos) delay(10L)
                }
                assertEquals(2, repoScanCalls.get())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun aContributionCalendarCancelledByLeavingLoadsOnReturn() =
        runBlocking {
            withContext(Dispatchers.Main) {}
            val profileCalls = AtomicInteger(0)
            val calendarCalls = AtomicInteger(0)
            val firstCalendarEntered = CompletableDeferred<Unit>()
            val repo =
                object : DeveloperProfileRepository {
                    override suspend fun getDeveloperProfile(username: String): Result<DeveloperProfile> {
                        profileCalls.incrementAndGet()
                        return Result.success(
                            DeveloperProfile(
                                login = username,
                                name = "Alice",
                                avatarUrl = "https://example.invalid/a.png",
                                bio = null,
                                company = null,
                                location = null,
                                email = null,
                                blog = null,
                                twitterUsername = null,
                                publicRepos = 0,
                                publicGists = 0,
                                followers = 10,
                                following = 1,
                                createdAt = "2020-01-01T00:00:00Z",
                                updatedAt = "2026-01-01T00:00:00Z",
                                htmlUrl = "https://github.com/$username",
                                userType = "User",
                            ),
                        )
                    }

                    override suspend fun getDeveloperRepositories(username: String): Result<DeveloperRepositories> =
                        Result.success(DeveloperRepositories(emptyList()))

                    override suspend fun getContributionCalendar(username: String): Result<ContributionCalendar> {
                        if (calendarCalls.incrementAndGet() == 1) {
                            firstCalendarEntered.complete(Unit)
                            delay(60_000L)
                        }
                        return Result.success(ContributionCalendar(totalLastYear = 7, days = emptyList()))
                    }
                }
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

            val vm = DeveloperProfileViewModel("acme", repo, favRepo)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { firstCalendarEntered.await() }
                withTimeout(5_000L) {
                    while (vm.state.value.profile == null || vm.state.value.isLoadingRepos) delay(10L)
                }

                vm.onSceneParked()
                withTimeout(5_000L) {
                    while (vm.state.value.isLoadingContributions) delay(10L)
                }
                assertNull(vm.state.value.contributions)

                vm.onSceneVisible()
                withTimeout(5_000L) {
                    while (vm.state.value.contributions == null) delay(10L)
                }
                assertEquals(
                    7,
                    vm.state.value.contributions
                        ?.totalLastYear,
                )
                assertEquals(2, calendarCalls.get())
                assertEquals(1, profileCalls.get())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun developerProfileShowsCooldownNoticeOnRateLimitAndAutoReloadsWhenCleared() =
        runBlocking {
            withContext(Dispatchers.Main) {}
            val statusFlow = MutableStateFlow(GatewayUiStatus(activeCooldowns = 1, networkGeneration = 1L))
            val observer =
                object : GatewayStatusObserver {
                    override val statusFlow = statusFlow
                }
            val profileCalls = AtomicInteger(0)
            val repo =
                object : DeveloperProfileRepository {
                    override suspend fun getDeveloperProfile(username: String): Result<DeveloperProfile> =
                        if (profileCalls.incrementAndGet() == 1) {
                            Result.failure(
                                RateLimitException(
                                    RateLimitInfo(
                                        limit = 60,
                                        remaining = 0,
                                        resetTimestamp = 0L,
                                        retryAfterSeconds = 45L,
                                    ),
                                ),
                            )
                        } else {
                            Result.success(
                                DeveloperProfile(
                                    login = username,
                                    name = "Alice",
                                    avatarUrl = "https://example.invalid/a.png",
                                    bio = null,
                                    company = null,
                                    location = null,
                                    email = null,
                                    blog = null,
                                    twitterUsername = null,
                                    publicRepos = 1,
                                    publicGists = 0,
                                    followers = 10,
                                    following = 1,
                                    createdAt = "2020-01-01T00:00:00Z",
                                    updatedAt = "2026-01-01T00:00:00Z",
                                    htmlUrl = "https://github.com/$username",
                                    userType = "Organization",
                                ),
                            )
                        }

                    override suspend fun getDeveloperRepositories(username: String): Result<DeveloperRepositories> =
                        Result.success(DeveloperRepositories(emptyList()))

                    override suspend fun getContributionCalendar(username: String): Result<ContributionCalendar> =
                        Result.failure(UnsupportedOperationException())
                }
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

            val vm = DeveloperProfileViewModel("acme", repo, favRepo, gatewayStatusObserver = observer)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice !is GatewayAccessNotice.CooldownActive) delay(10L)
                }
                val notice = vm.state.value.accessNotice as GatewayAccessNotice.CooldownActive
                assertEquals(45_000L, notice.remainingMs)
                assertEquals(1, profileCalls.get())

                statusFlow.value = GatewayUiStatus(activeCooldowns = 0, networkGeneration = 2L)
                withTimeout(5_000L) {
                    while (vm.state.value.profile
                            ?.login != "acme" || vm.state.value.accessNotice != null
                    ) {
                        delay(10L)
                    }
                }
                assertNull(vm.state.value.accessNotice)
                assertEquals(2, profileCalls.get())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun refusedReleaseChecksKeepTheNoticeUntilTheyAreLoadedOnReturn() =
        runBlocking {
            withContext(Dispatchers.Main) {}
            val statusFlow = MutableStateFlow(GatewayUiStatus(activeCooldowns = 1, networkGeneration = 1L))
            val observer =
                object : GatewayStatusObserver {
                    override val statusFlow = statusFlow
                }
            val repoCalls = AtomicInteger(0)
            val repo =
                object : DeveloperProfileRepository {
                    override suspend fun getDeveloperProfile(username: String): Result<DeveloperProfile> = Result.success(profile(username))

                    override suspend fun getDeveloperRepositories(username: String): Result<DeveloperRepositories> =
                        if (repoCalls.incrementAndGet() == 1) {
                            Result.success(
                                DeveloperRepositories(
                                    repositories = listOf(repository(1L, hasReleases = true), repository(2L, hasReleases = false)),
                                    refusal = RateLimitException(RateLimitInfo(limit = 60, remaining = 0, resetTimestamp = 0L)),
                                ),
                            )
                        } else {
                            Result.success(DeveloperRepositories(listOf(repository(1L, true), repository(2L, true))))
                        }

                    override suspend fun getContributionCalendar(username: String): Result<ContributionCalendar> =
                        Result.failure(UnsupportedOperationException())
                }
            val favRepo =
                Proxy.newProxyInstance(
                    FavouritesRepository::class.java.classLoader,
                    arrayOf(FavouritesRepository::class.java),
                ) { _, _, _ -> null } as FavouritesRepository

            val vm = DeveloperProfileViewModel("acme", repo, favRepo, gatewayStatusObserver = observer)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }

            suspend fun awaitRepos(vararg ids: Long) =
                withTimeout(5_000L) {
                    while (vm.state.value.filteredRepositories
                            .map { it.id } != ids.toList()
                    ) {
                        delay(10L)
                    }
                }
            try {
                awaitRepos(1L)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice == null) delay(10L)
                }

                statusFlow.value = GatewayUiStatus(activeCooldowns = 0, networkGeneration = 2L)
                delay(80L)
                assertTrue(vm.state.value.accessNotice is GatewayAccessNotice.CooldownActive)
                assertEquals(1, repoCalls.get())

                vm.onSceneParked()
                vm.onSceneVisible()
                awaitRepos(1L, 2L)
                assertNull(vm.state.value.accessNotice)
                assertEquals(2, repoCalls.get())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    private fun profile(username: String) =
        DeveloperProfile(
            login = username,
            name = "Alice",
            avatarUrl = "https://example.invalid/a.png",
            bio = null,
            company = null,
            location = null,
            email = null,
            blog = null,
            twitterUsername = null,
            publicRepos = 2,
            publicGists = 0,
            followers = 10,
            following = 1,
            createdAt = "2020-01-01T00:00:00Z",
            updatedAt = "2026-01-01T00:00:00Z",
            htmlUrl = "https://github.com/$username",
            userType = "Organization",
        )

    private fun repository(
        id: Long,
        hasReleases: Boolean,
    ) = DeveloperRepository(
        id = id,
        name = "repo$id",
        fullName = "acme/repo$id",
        description = null,
        htmlUrl = "https://github.com/acme/repo$id",
        stargazersCount = 1,
        forksCount = 0,
        openIssuesCount = 0,
        language = null,
        hasReleases = hasReleases,
        hasInstallableAssets = hasReleases,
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
