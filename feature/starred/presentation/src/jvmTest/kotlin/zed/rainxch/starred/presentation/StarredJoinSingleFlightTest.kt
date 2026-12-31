package zed.rainxch.starred.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.starred.presentation.model.StarredSortRule
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import zed.rainxch.core.domain.model.repository.StarredRepository as StarredRepoModel

class StarredJoinSingleFlightTest {
    @Test
    fun syncStarredReposJoinsSingleFlightAndBlocksDuplicateRefreshes() =
        runBlocking {
            val syncCalls = AtomicInteger(0)
            val syncEntered = CompletableDeferred<Unit>()
            val releaseSync = CompletableDeferred<Unit>()

            val sessionRepo =
                object : UserSessionRepository {
                    override fun isUserLoggedIn(): Flow<Boolean> = MutableStateFlow(true)

                    override fun getUser(): Flow<UserProfile?> = MutableStateFlow(null)

                    override suspend fun isCurrentlyUserLoggedIn(): Boolean = true

                    override val lastKnownSession: SessionSnapshot? = null

                    override suspend fun primeSession() = Unit

                    override fun clearLastKnownSession() = Unit

                    override val sessionExpiredEvent = MutableSharedFlow<Unit>()

                    override suspend fun notifySessionExpired(tokenKey: String?) = Unit

                    override suspend fun notifyRequestSucceeded(tokenKey: String?) = Unit

                    override suspend fun logout() = Unit
                }

            val starredRepo =
                object : StarredRepository {
                    override fun getAllStarred(): Flow<List<StarredRepoModel>> = flowOf(emptyList())

                    override suspend fun isStarred(repoId: Long): Boolean = false

                    override suspend fun verifyStarred(
                        owner: String,
                        repo: String,
                    ): Boolean? = null

                    override suspend fun setStarred(
                        owner: String,
                        repo: String,
                        starred: Boolean,
                    ): Result<Unit> = Result.success(Unit)

                    override suspend fun syncStarredRepos(forceRefresh: Boolean): Result<Unit> {
                        val count = syncCalls.incrementAndGet()
                        if (count == 1) {
                            syncEntered.complete(Unit)
                            releaseSync.await()
                        }
                        return Result.success(Unit)
                    }

                    override suspend fun fetchStarredForUsername(username: String): Result<List<StarredRepoModel>> =
                        Result.success(emptyList())

                    override suspend fun getLastSyncTime(): Long? = null

                    override suspend fun needsSync(): Boolean = true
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

            val tweaksRepo =
                Proxy.newProxyInstance(
                    TweaksRepository::class.java.classLoader,
                    arrayOf(TweaksRepository::class.java),
                ) { _, method, _ ->
                    when (method.name) {
                        "getStarredSortRule" -> flowOf(StarredSortRule.RecentlyStarred.name)
                        else -> emptyFlow<Any>()
                    }
                } as TweaksRepository

            val vm = StarredReposViewModel(sessionRepo, starredRepo, favRepo, tweaksRepo)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { syncEntered.await() }
                vm.onAction(StarredReposAction.OnRefresh)
                vm.onAction(StarredReposAction.OnRefresh)
                vm.onAction(StarredReposAction.OnRetrySync)
                delay(30L)
                assertEquals(1, syncCalls.get(), "Concurrent sync triggers must join active single-flight syncJob")

                releaseSync.complete(Unit)
                withTimeout(5_000L) {
                    while (vm.state.value.isSyncing) delay(10L)
                }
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
