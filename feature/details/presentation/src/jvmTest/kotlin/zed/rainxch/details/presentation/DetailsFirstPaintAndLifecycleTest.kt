package zed.rainxch.details.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.helpers.BrowserHelper
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.model.account.github.GithubUserProfile
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.repository.FavoriteRepo
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.ReviewsRepository
import zed.rainxch.core.domain.repository.SeenReposRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.scheduling.WriteSubmissionRunner
import zed.rainxch.core.domain.system.ApkInspector
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import zed.rainxch.details.domain.model.CachedReleases
import zed.rainxch.details.domain.model.RepoStats
import zed.rainxch.details.domain.model.TranslationResult
import zed.rainxch.details.domain.model.WindowsZip
import zed.rainxch.details.domain.repository.DetailsRepository
import zed.rainxch.details.domain.repository.LanguageCode
import zed.rainxch.details.domain.repository.ReadmeContent
import zed.rainxch.details.domain.repository.ReadmePath
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.domain.system.AttestationVerifier
import zed.rainxch.details.domain.system.InstallationManager
import zed.rainxch.details.presentation.components.states.ErrorKind
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LargeClass")
class DetailsFirstPaintAndLifecycleTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        appScope.cancel()
    }

    private inner class FakeDetailsRepository(
        var onGetRepo: suspend () -> GithubRepoSummary = { sampleRepo() },
        var onRefreshRepo: suspend () -> GithubRepoSummary = { sampleRepo() },
        var onGetLatest: suspend () -> GithubRelease? = { null },
        var onGetCachedReleases: suspend () -> CachedReleases? = { null },
        var onGetAllReleases: suspend (bypassCache: Boolean) -> List<GithubRelease> = { emptyList() },
        var onGetReadme: suspend () -> Triple<ReadmeContent, LanguageCode?, ReadmePath>? = {
            Triple("# Readme", "en", "README.md")
        },
        var onGetStats: suspend () -> RepoStats = { RepoStats(stars = 42, forks = 7, openIssues = 3) },
    ) : DetailsRepository {
        val latestCalls = AtomicInteger(0)
        val allReleasesCalls = AtomicInteger(0)
        val readmeCalls = AtomicInteger(0)
        val refreshRepoCalls = AtomicInteger(0)

        override suspend fun getRepositoryById(id: Long): GithubRepoSummary = onGetRepo()

        override suspend fun getRepositoryByOwnerAndName(
            owner: String,
            name: String,
            sourceHost: String?,
        ): GithubRepoSummary = onGetRepo()

        override suspend fun refreshRepository(
            owner: String,
            name: String,
        ): GithubRepoSummary {
            refreshRepoCalls.incrementAndGet()
            return onRefreshRepo()
        }

        override suspend fun getLatestPublishedRelease(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
        ): GithubRelease? {
            latestCalls.incrementAndGet()
            return onGetLatest()
        }

        override suspend fun getAllReleases(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
            bypassCache: Boolean,
            allowStale: Boolean,
            preferDirectSource: Boolean,
        ): List<GithubRelease> {
            allReleasesCalls.incrementAndGet()
            return onGetAllReleases(bypassCache)
        }

        override suspend fun getWindowsZip(
            owner: String,
            repo: String,
        ): Result<WindowsZip?> = Result.success(null)

        override suspend fun getCachedReleases(
            owner: String,
            repo: String,
            sourceHost: String?,
        ): CachedReleases? = onGetCachedReleases()

        override suspend fun getReadme(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
        ): Triple<ReadmeContent, LanguageCode?, ReadmePath>? {
            readmeCalls.incrementAndGet()
            return onGetReadme()
        }

        override suspend fun getRepoStats(
            owner: String,
            repo: String,
            sourceHost: String?,
        ): RepoStats = onGetStats()

        override suspend fun getUserProfile(username: String): GithubUserProfile =
            GithubUserProfile(
                id = 1L,
                login = username,
                name = username,
                bio = null,
                avatarUrl = "",
                htmlUrl = "",
                followers = 1,
                following = 1,
                publicRepos = 1,
                location = null,
                company = null,
                blog = null,
                twitterUsername = null,
            )

        override suspend fun checkAttestations(
            owner: String,
            repo: String,
            sha256Digest: String,
        ): Boolean = false

        override suspend fun fetchRawMarkdown(url: String): String? = null
    }

    private fun sampleRepo(
        id: Long = 100L,
        name: String = "demo-app",
    ) = GithubRepoSummary(
        id = id,
        name = name,
        fullName = "acme/$name",
        owner = GithubUser(id = 1L, login = "acme", avatarUrl = "", htmlUrl = ""),
        description = "Demo repository",
        defaultBranch = "main",
        htmlUrl = "https://github.com/acme/$name",
        stargazersCount = 42,
        forksCount = 7,
        language = "Kotlin",
        topics = emptyList(),
        releasesUrl = "",
        updatedAt = "2026-01-01T00:00:00Z",
    )

    private fun sampleRelease(
        id: Long,
        tag: String,
        assetName: String = "demo-$tag-arm64.apk",
    ) = GithubRelease(
        id = id,
        tagName = tag,
        name = "Release $tag",
        author = GithubUser(id = 1L, login = "acme", avatarUrl = "", htmlUrl = ""),
        publishedAt = "2026-01-01T00:00:00Z",
        description = "Notes for $tag",
        assets =
            listOf(
                GithubAsset(
                    id = id * 10L,
                    name = assetName,
                    contentType = "application/vnd.android.package-archive",
                    size = 1_024L,
                    downloadUrl = "https://example.com/$assetName",
                    uploader = GithubUser(id = 1L, login = "acme", avatarUrl = "", htmlUrl = ""),
                ),
            ),
        tarballUrl = "",
        zipballUrl = "",
        htmlUrl = "https://github.com/acme/demo-app/releases/tag/$tag",
    )

    private fun <T> proxyStub(clazz: Class<T>): T =
        clazz.cast(
            Proxy.newProxyInstance(clazz.classLoader, arrayOf(clazz)) { _, method, _ ->
                when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Flow::class.java -> emptyFlow<Any>()
                    else -> null
                }
            },
        )

    @Suppress("LongMethod")
    private fun buildFixture(
        detailsRepo: FakeDetailsRepository,
        autoLoadSections: Boolean = true,
        onIsFavourite: suspend () -> Boolean = { false },
        onToggleFavourite: suspend (FavoriteRepo) -> Unit = {},
        onIsStarred: suspend () -> Boolean = { false },
        onVerifyStarred: suspend () -> Boolean? = { null },
        onSetStarred: suspend (Boolean) -> Unit = {},
    ): Pair<DetailsViewModel, ViewModelStore> {
        val favState = AtomicBoolean(false)
        val favRepo =
            object : FavouritesRepository by proxyStub(FavouritesRepository::class.java) {
                override suspend fun isFavoriteSync(repoId: Long): Boolean = if (favState.get()) true else onIsFavourite()

                override suspend fun toggleFavorite(repo: FavoriteRepo) {
                    favState.set(!favState.get())
                    onToggleFavourite(repo)
                }
            }
        val starRepo =
            object : StarredRepository by proxyStub(StarredRepository::class.java) {
                override suspend fun isStarred(repoId: Long): Boolean = onIsStarred()

                override suspend fun verifyStarred(
                    owner: String,
                    repo: String,
                ): Boolean? = onVerifyStarred()

                override suspend fun setStarred(
                    owner: String,
                    repo: String,
                    starred: Boolean,
                ): Result<Unit> {
                    onSetStarred(starred)
                    return Result.success(Unit)
                }

                override suspend fun syncStarredRepos(forceRefresh: Boolean): Result<Unit> = Result.success(Unit)
            }
        val tweaksRepo =
            object : TweaksRepository by proxyStub(TweaksRepository::class.java) {
                override fun getAutoTranslateEnabled(): Flow<Boolean> = flowOf(false)

                override fun getShowAllPlatforms(): Flow<Boolean> = flowOf(false)

                override fun getDetailAutoLoadSections(): Flow<Boolean> = flowOf(autoLoadSections)

                override fun getApkInspectCoachmarkShown(): Flow<Boolean> = flowOf(true)

                override fun getChannelChipCoachmarkShown(): Flow<Boolean> = flowOf(true)
            }
        val installedRepo =
            object : InstalledAppsRepository by proxyStub(InstalledAppsRepository::class.java) {
                override fun getAppsByRepoIdAsFlow(repoId: Long): Flow<List<InstalledApp>> = flowOf(emptyList())

                override suspend fun getAppsByRepoId(repoId: Long): List<InstalledApp> = emptyList()
            }
        val sessionRepo =
            object : UserSessionRepository by proxyStub(UserSessionRepository::class.java) {
                override fun isUserLoggedIn(): Flow<Boolean> = flowOf(true)

                override suspend fun isCurrentlyUserLoggedIn(): Boolean = true
            }
        val installer =
            Proxy.newProxyInstance(
                Installer::class.java.classLoader,
                arrayOf(Installer::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "detectSystemArchitecture" -> SystemArchitecture.AARCH64
                    "isAssetInstallable" -> true
                    "choosePrimaryAsset" -> (args?.firstOrNull() as? List<*>)?.firstOrNull()
                    "isObtainiumInstalled", "isAppManagerInstalled" -> false
                    else -> null
                }
            } as Installer
        val packageMonitor =
            object : PackageMonitor {
                override suspend fun isPackageInstalled(packageName: String): Boolean = false

                override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? = null

                override suspend fun getAllInstalledPackageNames(): Set<String> = emptySet()

                override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

                override fun canEnumerateInstalledPackages(): Boolean = true
            }
        val translationRepo =
            object : TranslationRepository {
                override suspend fun translate(
                    text: String,
                    targetLanguage: String,
                    sourceLanguage: String,
                ): TranslationResult = TranslationResult(text, "en")

                override fun getDeviceLanguageCode(): String = "en"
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
        val syncUseCase = SyncInstalledAppsUseCase(packageMonitor, installedRepo, Platform.ANDROID, logger)
        val vm =
            DetailsViewModel(
                repositoryId = 100L,
                ownerParam = "acme",
                repoParam = "demo-app",
                sourceHostParam = null,
                detailsRepository = detailsRepo,
                installer = installer,
                platform = Platform.ANDROID,
                helper = proxyStub(BrowserHelper::class.java),
                shareManager = proxyStub(ShareManager::class.java),
                installedAppsRepository = installedRepo,
                favouritesRepository = favRepo,
                starredRepository = starRepo,
                packageMonitor = packageMonitor,
                syncInstalledAppsUseCase = syncUseCase,
                translationRepository = translationRepo,
                logger = logger,
                isComingFromUpdate = false,
                tweaksRepository = tweaksRepo,
                seenReposRepository = proxyStub(SeenReposRepository::class.java),
                installationManager = proxyStub(InstallationManager::class.java),
                attestationVerifier = proxyStub(AttestationVerifier::class.java),
                downloadOrchestrator = proxyStub(DownloadOrchestrator::class.java),
                externalImportRepository = proxyStub(ExternalImportRepository::class.java),
                apkInspector = proxyStub(ApkInspector::class.java),
                systemInstallSerializer = proxyStub(SystemInstallSerializer::class.java),
                userSessionRepository = sessionRepo,
                reviewsRepository = proxyStub(ReviewsRepository::class.java),
                appScope = appScope,
                writeSubmissionRunner = WriteSubmissionRunner(scope = appScope),
            )
        val store = ViewModelStore()
        ViewModelProvider
            .create(
                store = store,
                factory =
                    object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(
                            modelClass: KClass<T>,
                            extras: CreationExtras,
                        ): T = vm as T
                    },
            )[DetailsViewModel::class]
        return vm to store
    }

    @Test
    fun headerAndLatestReleasePreviewPaintBeforeSlowFullReleasesAndReadme() =
        runBlocking {
            val allReleasesGate = CompletableDeferred<List<GithubRelease>>()
            val readmeGate = CompletableDeferred<Triple<ReadmeContent, LanguageCode?, ReadmePath>?>()
            val statsGate = CompletableDeferred<RepoStats>()
            val preview = sampleRelease(id = 15L, tag = "v1.5.0-preview")
            val full = listOf(sampleRelease(id = 20L, tag = "v2.0.0"), preview)

            val repo =
                FakeDetailsRepository(
                    onGetLatest = { preview },
                    onGetAllReleases = { allReleasesGate.await() },
                    onGetReadme = { readmeGate.await() },
                    onGetStats = { statsGate.await() },
                )
            val (vm, store) = buildFixture(repo)
            val collectJob = launch { vm.state.collect {} }
            try {
                val previewState =
                    withTimeout(5_000L) {
                        vm.state.first { it.repository != null && it.selectedRelease?.tagName == "v1.5.0-preview" }
                    }
                assertNotNull(previewState.primaryAsset, "CTA slot must light up from /releases/latest preview")
                assertTrue(previewState.areSectionsPending, "Full sections must still be pending before list returns")
                assertFalse(previewState.sectionsLoad.showsCard, "A normal load must not show the card")
                assertNull(previewState.readmeMarkdown)
                assertNull(previewState.stats)

                allReleasesGate.complete(full)
                val upgraded =
                    withTimeout(5_000L) {
                        vm.state.first { !it.areSectionsPending && it.selectedRelease?.tagName == "v2.0.0" }
                    }
                assertEquals(2, upgraded.allReleases.size)
                assertFalse(upgraded.isLoading)

                statsGate.complete(RepoStats(stars = 99, forks = 10, openIssues = 1))
                readmeGate.complete(Triple("# Full Readme", "en", "README.md"))
                val settled =
                    withTimeout(5_000L) {
                        vm.state.first { it.readmeMarkdown == "# Full Readme" && it.stats?.stars == 99 }
                    }
                assertEquals(SectionsLoadPhase.Loaded, settled.sectionsLoad.phase)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun releaseListKeepsTheFilePickedInThePreview() =
        runBlocking {
            val allReleasesGate = CompletableDeferred<List<GithubRelease>>()
            val arm = sampleRelease(id = 15L, tag = "v1.5.0")
            val universal = arm.assets.first().copy(id = 151L, name = "demo-v1.5.0-universal.apk")
            val preview = arm.copy(assets = arm.assets + universal)
            val repo =
                FakeDetailsRepository(
                    onGetLatest = { preview },
                    onGetAllReleases = { allReleasesGate.await() },
                )
            val (vm, store) = buildFixture(repo)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { vm.state.first { it.selectedRelease?.tagName == "v1.5.0" } }
                vm.onAction(DetailsAction.SelectDownloadAsset(universal))

                allReleasesGate.complete(listOf(sampleRelease(id = 20L, tag = "v2.0.0"), preview))
                val loaded = withTimeout(5_000L) { vm.state.first { it.allReleases.size == 2 } }
                assertEquals("v1.5.0", loaded.selectedRelease?.tagName)
                assertEquals(universal.name, loaded.primaryAsset?.name)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun failedReleaseListKeepsThePreviewInstallable() =
        runBlocking {
            val allReleasesGate = CompletableDeferred<List<GithubRelease>>()
            val repo =
                FakeDetailsRepository(
                    onGetLatest = { sampleRelease(id = 15L, tag = "v1.5.0") },
                    onGetAllReleases = { allReleasesGate.await() },
                )
            val (vm, store) = buildFixture(repo)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { vm.state.first { it.primaryAsset != null } }

                allReleasesGate.completeExceptionally(IOException("connection reset"))
                val failed = withTimeout(5_000L) { vm.state.first { it.sectionsLoad.phase == SectionsLoadPhase.Failed } }
                assertEquals("v1.5.0", failed.selectedRelease?.tagName)
                assertNotNull(failed.primaryAsset)
                assertTrue(failed.releasesLoadFailed)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun favouriteAndStarExecuteWhileSlowSectionsInFlightAndAreNotOverwrittenByLateInitialReads() =
        runBlocking {
            val allReleasesGate = CompletableDeferred<List<GithubRelease>>()
            val readmeGate = CompletableDeferred<Triple<ReadmeContent, LanguageCode?, ReadmePath>?>()
            val initFavGate = CompletableDeferred<Boolean>()
            val initStarGate = CompletableDeferred<Boolean>()
            val toggleFavCalls = AtomicInteger(0)
            val setStarCalls = AtomicInteger(0)
            val starWriteDone = CompletableDeferred<Unit>()

            val repo =
                FakeDetailsRepository(
                    onGetAllReleases = { allReleasesGate.await() },
                    onGetReadme = { readmeGate.await() },
                )
            val (vm, store) =
                buildFixture(
                    detailsRepo = repo,
                    onIsFavourite = { initFavGate.await() },
                    onToggleFavourite = { toggleFavCalls.incrementAndGet() },
                    onIsStarred = { initStarGate.await() },
                    onSetStarred = {
                        setStarCalls.incrementAndGet()
                        starWriteDone.complete(Unit)
                    },
                )
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { vm.state.first { it.repository != null } }

                vm.onAction(DetailsAction.OnToggleFavorite)
                vm.onAction(DetailsAction.OnToggleStar)

                withTimeout(5_000L) { starWriteDone.await() }
                val toggled =
                    withTimeout(5_000L) {
                        vm.state.first { it.isFavourite && it.isStarred }
                    }
                assertEquals(1, toggleFavCalls.get())
                assertEquals(1, setStarCalls.get())
                assertTrue(toggled.isFavourite)
                assertTrue(toggled.isStarred)

                initFavGate.complete(false)
                initStarGate.complete(false)
                allReleasesGate.complete(listOf(sampleRelease(id = 1L, tag = "v1.0.0")))
                readmeGate.complete(Triple("# Late Readme", "en", "README.md"))

                val settled = withTimeout(5_000L) { vm.state.first { it.readmeMarkdown == "# Late Readme" } }
                assertTrue(settled.isFavourite, "Late initial favourite read must not clobber user toggle")
                assertTrue(settled.isStarred, "Late initial star read must not clobber user toggle")
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun failedLoadShowsTheCardThatFitsTheError() =
        runBlocking {
            val failures =
                mapOf(
                    IOException("unexpected end of stream") to ErrorKind.OFFLINE,
                    IllegalStateException("HTTP 404: Not Found") to ErrorKind.NOT_FOUND,
                )
            failures.forEach { (failure, expected) ->
                val (vm, store) = buildFixture(FakeDetailsRepository(onGetRepo = { throw failure }))
                val collectJob = launch { vm.state.collect {} }
                try {
                    val failed = withTimeout(5_000L) { vm.state.first { it.errorMessage != null } }
                    assertEquals(expected, failed.errorKind)
                } finally {
                    collectJob.cancel()
                    store.clear()
                }
            }
        }

    @Test
    fun readmeFailureStaysOnThePageWhenTheReleaseListArrivesLater() =
        runBlocking {
            val allReleasesGate = CompletableDeferred<List<GithubRelease>>()
            val repo =
                FakeDetailsRepository(
                    onGetAllReleases = { allReleasesGate.await() },
                    onGetReadme = { throw IOException("connection reset") },
                )
            val (vm, store) = buildFixture(repo)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { vm.state.first { it.sectionsLoad.readmeFailed } }

                allReleasesGate.complete(listOf(sampleRelease(id = 1L, tag = "v1.0.0")))
                val loaded = withTimeout(5_000L) { vm.state.first { it.sectionsLoad.phase == SectionsLoadPhase.Loaded } }
                assertTrue(loaded.sectionsLoad.readmeFailed)

                repo.onGetReadme = { Triple("# Readme", "en", "README.md") }
                vm.onAction(DetailsAction.Refresh)
                val refreshed = withTimeout(5_000L) { vm.state.first { it.readmeMarkdown != null } }
                assertFalse(refreshed.sectionsLoad.readmeFailed)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun starMissingInTheLocalListIsCheckedOnGitHub() =
        runBlocking<Unit> {
            val (vm, store) = buildFixture(FakeDetailsRepository(), onVerifyStarred = { true })
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { vm.state.first { it.isStarred } }
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun lateStarCheckNeverOverridesTheUsersTap() =
        runBlocking {
            val checkEntered = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Unit>()
            val writeEntered = CompletableDeferred<Unit>()
            val (vm, store) =
                buildFixture(
                    FakeDetailsRepository(),
                    onVerifyStarred = {
                        checkEntered.complete(Unit)
                        answer.await()
                        true
                    },
                    onSetStarred = {
                        writeEntered.complete(Unit)
                        error("star write failed")
                    },
                )
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { checkEntered.await() }
                vm.onAction(DetailsAction.OnToggleStar)
                withTimeout(5_000L) { writeEntered.await() }

                answer.complete(Unit)
                delay(100L)
                assertFalse(vm.state.value.isStarred, "A late answer must not undo the user's tap")
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun manualRefreshPreemptsSlowInitialLoadOnceHeaderIsVisibleAndRejectsLateInitialReleases() =
        runBlocking {
            val initialReleasesEntered = CompletableDeferred<Unit>()
            val initialReleasesGate = CompletableDeferred<List<GithubRelease>>()
            val readmeGate = CompletableDeferred<Triple<ReadmeContent, LanguageCode?, ReadmePath>?>()

            val repo =
                FakeDetailsRepository(
                    onGetAllReleases = { bypassCache ->
                        if (!bypassCache) {
                            initialReleasesEntered.complete(Unit)
                            initialReleasesGate.await()
                        } else {
                            listOf(sampleRelease(id = 30L, tag = "v3.0.0-refreshed"))
                        }
                    },
                    onGetReadme = { readmeGate.await() },
                )
            val (vm, store) = buildFixture(repo)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { initialReleasesEntered.await() }
                withTimeout(5_000L) { vm.state.first { it.repository != null } }

                readmeGate.complete(Triple("# Refreshed Readme", "en", "README.md"))
                vm.onAction(DetailsAction.Refresh)

                val refreshed =
                    withTimeout(5_000L) {
                        vm.state.first { !it.isRefreshing && it.selectedRelease?.tagName == "v3.0.0-refreshed" }
                    }
                assertEquals(1, repo.refreshRepoCalls.get())
                assertEquals("# Refreshed Readme", refreshed.readmeMarkdown)
                assertFalse(refreshed.isLoading)

                initialReleasesGate.complete(listOf(sampleRelease(id = 1L, tag = "v0.1.0-stale")))
                delay(100L)
                assertEquals(
                    "v3.0.0-refreshed",
                    vm.state.value.selectedRelease
                        ?.tagName,
                )
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun failedRefreshThatReplacedTheFirstLoadStartsItAgain() =
        runBlocking {
            val firstLoadEntered = CompletableDeferred<Unit>()
            val releaseCalls = AtomicInteger(0)
            val repo =
                FakeDetailsRepository(
                    onRefreshRepo = { error("refresh failed") },
                    onGetAllReleases = {
                        if (releaseCalls.incrementAndGet() == 1) {
                            firstLoadEntered.complete(Unit)
                            awaitCancellation()
                        } else {
                            listOf(sampleRelease(id = 1L, tag = "v1.0.0"))
                        }
                    },
                )
            val (vm, store) = buildFixture(repo)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { firstLoadEntered.await() }
                vm.onAction(DetailsAction.Refresh)

                val loaded = withTimeout(5_000L) { vm.state.first { it.allReleases.isNotEmpty() } }
                assertFalse(loaded.isLoading)
                assertFalse(loaded.isRefreshing)
                assertEquals(SectionsLoadPhase.Loaded, loaded.sectionsLoad.phase)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun refreshKeepsIssuesTurnedOffWhenTheServerLeavesTheFlagOut() =
        runBlocking {
            val repo =
                FakeDetailsRepository(
                    onGetRepo = { sampleRepo().copy(hasIssues = false) },
                    onRefreshRepo = { sampleRepo().copy(description = "Refreshed") },
                    onGetAllReleases = { listOf(sampleRelease(id = 1L, tag = "v1.0.0")) },
                )
            val (vm, store) = buildFixture(repo)
            val collectJob = launch { vm.state.collect {} }
            try {
                val loaded = withTimeout(5_000L) { vm.state.first { it.allReleases.isNotEmpty() && it.stats != null } }
                assertEquals(false, loaded.repository?.hasIssues)
                assertEquals(0, loaded.stats?.openIssues)

                vm.onAction(DetailsAction.Refresh)
                val refreshed = withTimeout(5_000L) { vm.state.first { it.repository?.description == "Refreshed" } }
                assertEquals(false, refreshed.repository?.hasIssues)
                assertEquals(0, refreshed.stats?.openIssues)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun issueCountStaysWhenIssuesAreOn() =
        runBlocking {
            val (vm, store) = buildFixture(FakeDetailsRepository())
            val collectJob = launch { vm.state.collect {} }
            try {
                val loaded = withTimeout(5_000L) { vm.state.first { it.stats != null } }
                assertEquals(true, loaded.repository?.hasIssues)
                assertEquals(3, loaded.stats?.openIssues)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun cancelledRefreshStopsTheSpinner() =
        runBlocking<Unit> {
            val repo =
                FakeDetailsRepository(
                    onRefreshRepo = { withTimeout(200L) { awaitCancellation() } },
                    onGetAllReleases = { listOf(sampleRelease(id = 1L, tag = "v1.0.0")) },
                )
            val (vm, store) = buildFixture(repo)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { vm.state.first { it.allReleases.isNotEmpty() } }

                vm.onAction(DetailsAction.Refresh)
                withTimeout(5_000L) { vm.state.first { it.isRefreshing } }
                withTimeout(5_000L) { vm.state.first { !it.isRefreshing } }
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun readmeCutOffByASubPageIsReadAgainOnReturn() =
        runBlocking {
            val readmeEntered = CompletableDeferred<Unit>()
            val repo =
                FakeDetailsRepository(
                    onGetAllReleases = { listOf(sampleRelease(id = 1L, tag = "v1.0.0")) },
                    onGetReadme = {
                        readmeEntered.complete(Unit)
                        awaitCancellation()
                    },
                )
            val (vm, store) = buildFixture(repo)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { readmeEntered.await() }
                withTimeout(5_000L) { vm.state.first { it.allReleases.isNotEmpty() } }

                vm.cancelExclusiveReads()
                repo.onGetReadme = { Triple("# Readme", "en", "README.md") }
                vm.onSceneEntered()

                val resumed = withTimeout(5_000L) { vm.state.first { it.readmeMarkdown != null } }
                assertEquals("# Readme", resumed.readmeMarkdown)
                assertEquals(1, repo.allReleasesCalls.get(), "The loaded release list must not be read again")
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun deferredSectionsToggleDefersInitialFetchAllowsRetryAndSerializesOverlappingRequests() =
        runBlocking {
            val secondLoadGate = CompletableDeferred<List<GithubRelease>>()
            val secondLoadEntered = CompletableDeferred<Unit>()
            val releaseAttempt = AtomicInteger(0)
            val readmeAttempt = AtomicInteger(0)

            val repo =
                FakeDetailsRepository(
                    onGetAllReleases = {
                        when (releaseAttempt.incrementAndGet()) {
                            1 -> {
                                listOf(sampleRelease(id = 10L, tag = "v1.0.0"))
                            }

                            else -> {
                                secondLoadEntered.complete(Unit)
                                secondLoadGate.await()
                            }
                        }
                    },
                    onGetReadme = {
                        if (readmeAttempt.incrementAndGet() == 1) {
                            error("readme transient failure")
                        } else {
                            Triple("# Unlocked Readme", "en", "README.md")
                        }
                    },
                )
            val (vm, store) = buildFixture(repo, autoLoadSections = false)
            val collectJob = launch { vm.state.collect {} }
            try {
                val initial = withTimeout(5_000L) { vm.state.first { it.repository != null && !it.isLoading } }
                assertEquals(SectionsLoadPhase.Deferred, initial.sectionsLoad.phase)
                assertTrue(initial.sectionsLoad.showsCard)
                assertEquals(0, repo.allReleasesCalls.get())
                assertEquals(0, repo.latestCalls.get())
                assertEquals(0, repo.readmeCalls.get())

                vm.onAction(DetailsAction.LoadDeferredSections)
                val partial =
                    withTimeout(5_000L) {
                        vm.state.first { it.sectionsLoad.phase == SectionsLoadPhase.Loaded && it.sectionsLoad.readmeFailed }
                    }
                assertEquals("v1.0.0", partial.selectedRelease?.tagName)
                assertTrue(partial.sectionsLoad.showsCard)

                vm.onAction(DetailsAction.LoadDeferredSections)
                withTimeout(5_000L) { secondLoadEntered.await() }
                // Overlapping Refresh and RetryReleases must be serialized by ReleaseWindowGate.
                vm.onAction(DetailsAction.Refresh)
                vm.onAction(DetailsAction.RetryReleases)
                delay(60L)
                assertEquals(2, repo.allReleasesCalls.get(), "Overlapping release windows must be rejected")

                secondLoadGate.complete(listOf(sampleRelease(id = 11L, tag = "v1.1.0")))
                val done =
                    withTimeout(5_000L) {
                        vm.state.first { !it.sectionsLoad.showsCard && it.readmeMarkdown == "# Unlocked Readme" }
                    }
                assertEquals("v1.1.0", done.selectedRelease?.tagName)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun silentRevalidationIsCancelledByRefreshAndLateStaleOutputCannotOverwriteNewerWindow() =
        runBlocking {
            val revalEntered = CompletableDeferred<Unit>()
            val revalCancelled = CompletableDeferred<Boolean>()
            val revalReleaseGate = CompletableDeferred<Unit>()
            val bypassCalls = AtomicInteger(0)
            val cached = CachedReleases(releases = listOf(sampleRelease(id = 1L, tag = "v1.0.0")), cachedAtEpochMs = 1L)

            val repo =
                FakeDetailsRepository(
                    onGetCachedReleases = { cached },
                    onGetAllReleases = { bypassCache ->
                        if (bypassCache && bypassCalls.incrementAndGet() == 1) {
                            revalEntered.complete(Unit)
                            try {
                                revalReleaseGate.await()
                            } catch (e: CancellationException) {
                                revalCancelled.complete(true)
                                throw e
                            }
                            listOf(sampleRelease(id = 2L, tag = "v1.0.0-late-reval"))
                        } else {
                            listOf(sampleRelease(id = 3L, tag = "v3.0.0-fresh"))
                        }
                    },
                )
            val (vm, store) = buildFixture(repo)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { revalEntered.await() }

                vm.onAction(DetailsAction.Refresh)
                assertTrue(withTimeout(5_000L) { revalCancelled.await() })
                val refreshed =
                    withTimeout(5_000L) {
                        vm.state.first { !it.isRefreshing && it.selectedRelease?.tagName == "v3.0.0-fresh" }
                    }
                assertEquals("v3.0.0-fresh", refreshed.selectedRelease?.tagName)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun sceneTeardownRejectsLateUnresponsiveReadsResumesOnReenterAndPreservesViewMapping() =
        runBlocking {
            val firstEntered = CompletableDeferred<Unit>()
            val allowStaleReturn = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)

            val repo =
                FakeDetailsRepository(
                    onGetAllReleases = {
                        if (calls.incrementAndGet() == 1) {
                            firstEntered.complete(Unit)
                            // Deliberately ignore cancellation via non-cancellable wait to prove generation guard.
                            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                allowStaleReturn.await()
                            }
                            listOf(sampleRelease(id = 9L, tag = "v0.9.0-stale"))
                        } else {
                            listOf(sampleRelease(id = 40L, tag = "v4.0.0-resumed"))
                        }
                    },
                )
            val (vm, store) = buildFixture(repo)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { firstEntered.await() }
                withTimeout(5_000L) { vm.state.first { it.repository != null && it.isLoading } }

                vm.cancelExclusiveReads()
                val paused = withTimeout(5_000L) { vm.state.first { !it.isLoading } }
                assertFalse(paused.areSectionsPending)
                assertEquals(SectionsLoadPhase.Deferred, paused.sectionsLoad.phase)

                allowStaleReturn.complete(Unit)
                delay(100L)
                assertNull(vm.state.value.selectedRelease, "Late stale result after teardown must be rejected")

                vm.onSceneEntered()
                val resumed =
                    withTimeout(5_000L) {
                        vm.state.first { !it.isLoading && it.selectedRelease?.tagName == "v4.0.0-resumed" }
                    }
                assertEquals("v4.0.0-resumed", resumed.selectedRelease?.tagName)
                assertTrue(resumed.selectedHasDeviceBuild)
                assertEquals(1, resumed.filteredReleases.size)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }
}
