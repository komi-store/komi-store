package zed.rainxch.apps.presentation.starred

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.apps.domain.repository.AppsRepository
import zed.rainxch.core.domain.model.repository.StarredPage
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import zed.rainxch.core.domain.model.repository.StarredRepository as StarredRepoModel

class StarredPickerBackfillTest {
    @Test
    @Suppress("LongMethod")
    fun releaseValidationBackfillsFromTheStarredFlowWithoutCallingAppsRepository() =
        runBlocking {
            val initial = star(42L, "alpha")
            val repository = FakeStarredRepository(initial, isSyncNeeded = true)
            val releaseCalls = AtomicInteger(0)
            val appsRepository =
                Proxy.newProxyInstance(
                    AppsRepository::class.java.classLoader,
                    arrayOf(AppsRepository::class.java),
                ) { _, method, _ ->
                    if (method.name == "getLatestRelease") releaseCalls.incrementAndGet()
                    null
                } as AppsRepository

            val viewModel = pickerViewModel(repository, appsRepository)
            withTimeout(5_000L) {
                while (viewModel.state.value.candidates
                        .isEmpty()
                ) {
                    delay(10L)
                }
            }
            val first =
                viewModel.state.value.candidates
                    .single()
            assertFalse(first.hasApkRelease)
            assertEquals(0, releaseCalls.get(), "the picker must not re-scan releases itself")
            assertEquals(listOf(1), repository.pageRequests)
            assertTrue(viewModel.state.value.hasMore)
            withTimeout(5_000L) {
                while (repository.backgroundSyncs.get() == 0) delay(10L)
            }

            repository.rows.value =
                listOf(
                    initial.copy(
                        latestVersion = "v2.0.0",
                        latestReleaseUrl = "https://github.com/acme/alpha/releases/tag/v2.0.0",
                    ),
                )
            withTimeout(5_000L) {
                while (viewModel.state.value.candidates
                        .single()
                        .latestReleaseTag != "v2.0.0"
                ) {
                    delay(10L)
                }
            }
            assertTrue(
                viewModel.state.value.candidates
                    .single()
                    .hasApkRelease,
            )
            assertEquals(0, releaseCalls.get())

            viewModel.onAction(StarredPickerAction.OnSearchChange("alpha"))
            assertEquals("alpha", viewModel.state.value.searchQuery)
        }

    @Test
    fun aFreshListOpensWithoutARequestAndGrowsWithAnUnfinishedSync() =
        runBlocking {
            val repository = FakeStarredRepository(star(42L, "alpha"), isSyncNeeded = false)
            val viewModel = pickerViewModel(repository)

            suspend fun awaitNames(vararg names: String) =
                withTimeout(5_000L) {
                    while (viewModel.state.value.candidates
                            .map { it.name } != names.toList()
                    ) {
                        delay(10L)
                    }
                }
            awaitNames("alpha")
            withTimeout(5_000L) {
                while (repository.backgroundSyncs.get() == 0) delay(10L)
            }

            repository.rows.value += star(43L, "beta")
            awaitNames("alpha", "beta")
            assertEquals(2, viewModel.state.value.totalStarred)
            assertEquals(emptyList(), repository.pageRequests)
        }

    @Test
    fun aFailedFirstLoadIsNotAnEmptyList() =
        runBlocking {
            val repository = FakeStarredRepository(initial = null, isSyncNeeded = true)
            repository.pageFailure = IOException("offline")
            val viewModel = pickerViewModel(repository)

            withTimeout(5_000L) {
                while (viewModel.state.value.errorMessage == null) delay(10L)
            }
            assertEquals(StarredPickerState.Phase.Empty, viewModel.state.value.phase)

            repository.pageFailure = null
            repository.rows.value = listOf(star(42L, "alpha"))
            viewModel.onAction(StarredPickerAction.OnRetry)
            withTimeout(5_000L) {
                while (viewModel.state.value.phase != StarredPickerState.Phase.Ready) delay(10L)
            }
            assertNull(viewModel.state.value.errorMessage)
        }

    private fun star(
        id: Long,
        name: String,
    ) = StarredRepoModel(
        repoId = id,
        repoName = name,
        repoOwner = "acme",
        repoOwnerAvatarUrl = "https://example.invalid/a.png",
        repoDescription = "An app",
        primaryLanguage = "Kotlin",
        repoUrl = "https://github.com/acme/$name",
        stargazersCount = 10,
        forksCount = 0,
        openIssuesCount = 0,
        latestVersion = null,
        latestReleaseUrl = null,
        starredAt = 100L,
        addedAt = 100L,
        lastSyncedAt = 100L,
    )

    private fun pickerViewModel(
        starredRepository: StarredRepository,
        appsRepository: AppsRepository = proxyOf { null },
    ) = StarredPickerViewModel(
        userSessionRepository = proxyOf { if (it == "isCurrentlyUserLoggedIn") true else null },
        starredRepository = starredRepository,
        installedAppsRepository = proxyOf { if (it == "getAllInstalledApps") flowOf(emptyList<Any>()) else null },
        appsRepository = appsRepository,
    )

    private inline fun <reified T : Any> proxyOf(crossinline answer: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            answer(method.name)
        } as T

    private class FakeStarredRepository(
        initial: StarredRepoModel?,
        private val isSyncNeeded: Boolean,
    ) : StarredRepository {
        val rows = MutableStateFlow(listOfNotNull(initial))
        var pageFailure: Exception? = null
        val pageRequests = mutableListOf<Int>()
        val backgroundSyncs = AtomicInteger(0)

        override fun getAllStarred(): Flow<List<StarredRepoModel>> = rows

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

        override suspend fun syncStarredRepos(forceRefresh: Boolean): Result<Unit> = Result.success(Unit)

        override suspend fun syncStarredPage(
            page: Int,
            forceRefresh: Boolean,
        ): Result<StarredPage> {
            pageRequests += page
            pageFailure?.let { return Result.failure(it) }
            return Result.success(StarredPage(page = page, repositories = rows.value, hasMore = true))
        }

        override fun startBackgroundFullSync() {
            backgroundSyncs.incrementAndGet()
        }

        override suspend fun fetchStarredForUsername(username: String): Result<List<StarredRepoModel>> = Result.success(emptyList())

        override suspend fun getLastSyncTime(): Long? = 100L

        override suspend fun needsSync(): Boolean = isSyncNeeded
    }
}
