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
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import zed.rainxch.core.domain.model.repository.StarredRepository as StarredRepoModel

class StarredPickerBackfillTest {
    @Test
    @Suppress("LongMethod")
    fun releaseValidationBackfillsFromTheStarredFlowWithoutCallingAppsRepository() =
        runBlocking {
            val initial =
                StarredRepoModel(
                    repoId = 42L,
                    repoName = "alpha",
                    repoOwner = "acme",
                    repoOwnerAvatarUrl = "https://example.invalid/a.png",
                    repoDescription = "Alpha app",
                    primaryLanguage = "Kotlin",
                    repoUrl = "https://github.com/acme/alpha",
                    stargazersCount = 10,
                    forksCount = 0,
                    openIssuesCount = 0,
                    latestVersion = null,
                    latestReleaseUrl = null,
                    starredAt = 100L,
                    addedAt = 100L,
                    lastSyncedAt = 100L,
                )
            val repository = FakeStarredRepository(initial)
            val releaseCalls = AtomicInteger(0)
            val appsRepository =
                Proxy.newProxyInstance(
                    AppsRepository::class.java.classLoader,
                    arrayOf(AppsRepository::class.java),
                ) { _, method, _ ->
                    if (method.name == "getLatestRelease") releaseCalls.incrementAndGet()
                    null
                } as AppsRepository
            val sessionRepository =
                Proxy.newProxyInstance(
                    UserSessionRepository::class.java.classLoader,
                    arrayOf(UserSessionRepository::class.java),
                ) { _, method, _ ->
                    if (method.name == "isCurrentlyUserLoggedIn") true else null
                } as UserSessionRepository
            val installedRepository =
                Proxy.newProxyInstance(
                    InstalledAppsRepository::class.java.classLoader,
                    arrayOf(InstalledAppsRepository::class.java),
                ) { _, method, _ ->
                    if (method.name == "getAllInstalledApps") flowOf(emptyList<Any>()) else null
                } as InstalledAppsRepository

            val viewModel =
                StarredPickerViewModel(
                    userSessionRepository = sessionRepository,
                    starredRepository = repository,
                    installedAppsRepository = installedRepository,
                    appsRepository = appsRepository,
                )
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

    private class FakeStarredRepository(
        initial: StarredRepoModel,
    ) : StarredRepository {
        val rows = MutableStateFlow(listOf(initial))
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
            return Result.success(StarredPage(page = page, repositories = rows.value, hasMore = true))
        }

        override fun startBackgroundFullSync() {
            backgroundSyncs.incrementAndGet()
        }

        override suspend fun fetchStarredForUsername(username: String): Result<List<StarredRepoModel>> = Result.success(emptyList())

        override suspend fun getLastSyncTime(): Long? = 100L

        override suspend fun needsSync(): Boolean = false
    }
}
