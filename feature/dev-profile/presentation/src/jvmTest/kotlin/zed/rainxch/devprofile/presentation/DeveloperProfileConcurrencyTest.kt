package zed.rainxch.devprofile.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.devprofile.domain.model.ContributionCalendar
import zed.rainxch.devprofile.domain.model.DeveloperProfile
import zed.rainxch.devprofile.domain.model.DeveloperRepository
import zed.rainxch.devprofile.domain.repository.DeveloperProfileRepository
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals

class DeveloperProfileConcurrencyTest {
    @Test
    fun retryWhileLoadActiveJoinsSingleFlightWithoutDuplicateProfileFetch() =
        runBlocking {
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

                    override suspend fun getDeveloperRepositories(username: String): Result<List<DeveloperRepository>> =
                        Result.success(emptyList())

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
