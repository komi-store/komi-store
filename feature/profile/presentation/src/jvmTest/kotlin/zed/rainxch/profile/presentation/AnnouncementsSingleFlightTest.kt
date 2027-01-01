package zed.rainxch.profile.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.helpers.BrowserHelper
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.announcement.AnnouncementCategory
import zed.rainxch.core.domain.model.announcement.AnnouncementsFeedSnapshot
import zed.rainxch.core.domain.repository.AnnouncementsRepository
import zed.rainxch.profile.presentation.announcements.AnnouncementsAction
import zed.rainxch.profile.presentation.announcements.AnnouncementsViewModel
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals

class AnnouncementsSingleFlightTest {
    @Test
    fun manualRefreshWhileInitialRefreshIsInFlightJoinsSingleFlight() =
        runBlocking {
            val refreshCalls = AtomicInteger(0)
            val refreshEntered = CompletableDeferred<Unit>()
            val releaseRefresh = CompletableDeferred<Unit>()

            val feedFlow =
                MutableStateFlow(
                    AnnouncementsFeedSnapshot(
                        items = emptyList(),
                        dismissedIds = emptySet(),
                        acknowledgedIds = emptySet(),
                        mutedCategories = emptySet(),
                        lastFetchedAtMillis = 0L,
                        lastRefreshFailed = false,
                    ),
                )

            val repo =
                object : AnnouncementsRepository {
                    override fun observeFeed(): Flow<AnnouncementsFeedSnapshot> = feedFlow

                    override suspend fun refresh(): Result<Unit> {
                        val call = refreshCalls.incrementAndGet()
                        if (call == 1) {
                            refreshEntered.complete(Unit)
                            releaseRefresh.await()
                        }
                        return Result.success(Unit)
                    }

                    override suspend fun dismiss(id: String) = Unit

                    override suspend fun acknowledge(id: String) = Unit

                    override suspend fun setMuted(
                        category: AnnouncementCategory,
                        muted: Boolean,
                    ) = Unit
                }

            val browserHelper =
                Proxy.newProxyInstance(
                    BrowserHelper::class.java.classLoader,
                    arrayOf(BrowserHelper::class.java),
                ) { _, _, _ -> Unit } as BrowserHelper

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

            val vm = AnnouncementsViewModel(repo, browserHelper, logger)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { refreshEntered.await() }
                vm.onAction(AnnouncementsAction.OnRefresh)
                vm.onAction(AnnouncementsAction.OnRefresh)
                delay(30L)
                assertEquals(1, refreshCalls.get(), "Manual refresh must join in-flight initial refresh")

                releaseRefresh.complete(Unit)
                withTimeout(5_000L) {
                    while (vm.state.value.isRefreshing) delay(10L)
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
