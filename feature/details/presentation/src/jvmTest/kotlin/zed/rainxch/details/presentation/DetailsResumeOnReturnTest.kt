package zed.rainxch.details.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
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
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.reviews.RatingSummary
import zed.rainxch.core.domain.model.reviews.ReviewSort
import zed.rainxch.core.domain.model.reviews.ReviewTarget
import zed.rainxch.core.domain.model.reviews.ReviewsPage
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
import zed.rainxch.core.domain.system.ApkInspector
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.OrchestratedDownload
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
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DetailsResumeOnReturnTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store = ViewModelStore()

    @AfterTest
    fun tearDown() {
        store.clear()
        appScope.cancel()
    }

    @Test
    fun reviewWrittenOnItsOwnPageShowsOnReturn() {
        val reviews = CountingReviews()
        val vm = createViewModel(reviews = reviews)
        onLoadedPage(vm) {
            vm.awaitState { it.reviewSummary?.count == 1 }
            awaitListener(reviews.changes.subscriptionCount)

            vm.cancelExclusiveReads()
            reviews.changes.emit(ReviewTarget(owner = "acme", name = "demo-app"))
            delay(SETTLE_MS)
            assertEquals(1, reviews.calls.get(), "A hidden page has no network")

            vm.onSceneEntered()
            // A slow main thread sees the change only after the return and then reads twice.
            vm.awaitState { state -> state.reviewSummary?.let { it.count >= 2 } == true }
        }
    }

    @Test
    fun finishedPageAsksForNothingOnReturn() {
        val details = FakeDetails()
        val reviews = CountingReviews()
        val vm = createViewModel(details = details, reviews = reviews)
        onLoadedPage(vm) {
            vm.awaitState { it.reviewSummary != null && it.stats != null }
            delay(SETTLE_MS)
            val asked = details.calls.get() + reviews.calls.get()

            vm.cancelExclusiveReads()
            vm.onSceneEntered()
            delay(SETTLE_MS)
            assertEquals(asked, details.calls.get() + reviews.calls.get())
        }
    }

    @Test
    fun autoTranslateTurnedOnElsewhereTranslatesOnReturn() {
        val autoTranslate = MutableStateFlow(false)
        val translations = AtomicInteger(0)
        val vm =
            createViewModel(
                autoTranslate = autoTranslate,
                onTranslate = { text, language ->
                    translations.incrementAndGet()
                    "[$language] $text"
                },
            )
        onLoadedPage(vm) {
            delay(SETTLE_MS)
            awaitListener(autoTranslate.subscriptionCount)

            vm.cancelExclusiveReads()
            autoTranslate.value = true
            delay(SETTLE_MS)
            assertEquals(0, translations.get(), "A hidden page has no network")

            vm.onSceneEntered()
            val translated =
                vm.awaitState { it.aboutTranslation.translatedText != null && it.whatsNewTranslation.translatedText != null }
            assertEquals("[de] # Readme", translated.aboutTranslation.translatedText)
            assertEquals("[de] Notes", translated.whatsNewTranslation.translatedText)
        }
    }

    @Test
    fun releasePickedBeforeTheTranslationStartsKeepsTheReadme() {
        val settingsRead = CompletableDeferred<Unit>()
        val older = release(asset(2L, "demo-old.apk")).copy(id = 9L, tagName = "v0.9.0", description = "Old notes")
        val vm =
            createViewModel(
                details = FakeDetails(onGetReleases = { listOf(release(asset(1L, "demo-arm64.apk")), older) }),
                autoTranslate =
                    flow {
                        settingsRead.await()
                        emit(true)
                    },
                onTranslate = { text, language -> "[$language] $text" },
            )
        onLoadedPage(vm) {
            delay(SETTLE_MS)
            vm.onAction(DetailsAction.SelectRelease(older))
            settingsRead.complete(Unit)

            val translated =
                vm.awaitState { it.aboutTranslation.translatedText != null && it.whatsNewTranslation.translatedText != null }
            assertEquals("[de] # Readme", translated.aboutTranslation.translatedText)
            assertEquals("[de] Old notes", translated.whatsNewTranslation.translatedText)
        }
    }

    @Test
    fun cutOffTranslationByHandStartsAgainInTheSameLanguage() {
        val entered = CompletableDeferred<Unit>()
        val vm =
            createViewModel(
                onTranslate = { text, language ->
                    if (entered.complete(Unit)) awaitCancellation()
                    "[$language] $text"
                },
            )
        onLoadedPage(vm) {
            vm.onAction(DetailsAction.TranslateAbout("fr"))
            withTimeout(TIMEOUT_MS) { entered.await() }

            vm.cancelExclusiveReads()
            vm.onSceneEntered()

            vm.awaitState { it.aboutTranslation.translatedText == "[fr] # Readme" }
        }
    }

    @Test
    fun cutOffRereadOfOldReleasesStartsAgainOnReturn() {
        val entered = CompletableDeferred<Unit>()
        val old = release(asset(1L, "demo-arm64.apk"))
        val vm =
            createViewModel(
                details =
                    FakeDetails(
                        onGetCached = { CachedReleases(releases = listOf(old), cachedAtEpochMs = 1L) },
                        onGetReleases = { attempt ->
                            if (attempt == 1) {
                                entered.complete(Unit)
                                awaitCancellation()
                            }
                            listOf(old.copy(id = 11L, tagName = "v1.1.0"), old)
                        },
                    ),
            )
        onLoadedPage(vm) {
            withTimeout(TIMEOUT_MS) { entered.await() }

            vm.cancelExclusiveReads()
            vm.onSceneEntered()

            vm.awaitState { it.allReleases.size == 2 }
        }
    }

    @Test
    fun listSavedByACutOffRefreshShowsOnReturn() {
        val old = release(asset(1L, "demo-arm64.apk"))
        val saved = MutableStateFlow(listOf(old))
        val statsCalls = AtomicInteger(0)
        val refreshEntered = CompletableDeferred<Unit>()
        val vm =
            createViewModel(
                details =
                    FakeDetails(
                        onGetCached = { CachedReleases(releases = saved.value, cachedAtEpochMs = System.currentTimeMillis()) },
                        onGetReleases = {
                            saved.value = listOf(old.copy(id = 11L, tagName = "v1.1.0"), old)
                            saved.value
                        },
                        onGetStats = {
                            if (statsCalls.incrementAndGet() == 2) {
                                refreshEntered.complete(Unit)
                                awaitCancellation()
                            }
                            STATS
                        },
                    ),
            )
        onLoadedPage(vm) {
            vm.awaitState { it.stats != null }
            vm.onAction(DetailsAction.Refresh)
            withTimeout(TIMEOUT_MS) {
                refreshEntered.await()
                saved.first { it.size == 2 }
            }
            assertEquals(1, vm.state.value.allReleases.size)

            vm.cancelExclusiveReads()
            vm.onSceneEntered()

            vm.awaitState { it.allReleases.size == 2 }
        }
    }

    @Test
    fun cutOffRefreshStartsAgainOnReturn() {
        val old = release(asset(1L, "demo-arm64.apk"))
        val refreshEntered = CompletableDeferred<Unit>()
        val vm =
            createViewModel(
                details =
                    FakeDetails(
                        onGetCached = { CachedReleases(releases = listOf(old), cachedAtEpochMs = System.currentTimeMillis()) },
                        onGetReleases = { attempt ->
                            if (attempt == 1) {
                                refreshEntered.complete(Unit)
                                awaitCancellation()
                            }
                            listOf(old.copy(id = 11L, tagName = "v1.1.0"), old)
                        },
                    ),
            )
        onLoadedPage(vm) {
            vm.awaitState { it.stats != null }
            vm.onAction(DetailsAction.Refresh)
            withTimeout(TIMEOUT_MS) { refreshEntered.await() }

            vm.cancelExclusiveReads()
            vm.onSceneEntered()

            vm.awaitState { it.allReleases.size == 2 && !it.isRefreshing }
        }
    }

    @Test
    fun openWindowsZipQuestionIsAskedAgainOnReturn() {
        val asked = AtomicInteger(0)
        val zip = release(asset(1L, "demo-windows.zip"))
        val details =
            FakeDetails(
                onGetReleases = { listOf(zip) },
                onGetWindowsZip = {
                    if (asked.incrementAndGet() == 1) {
                        Result.failure(IllegalStateException("not yet"))
                    } else {
                        Result.success(WindowsZip(tag = zip.tagName, fileNames = listOf("demo-windows.zip")))
                    }
                },
            )
        val vm = createViewModel(details = details, platform = Platform.WINDOWS)
        onLoadedPage(vm) {
            assertNull(vm.state.value.primaryAsset)

            vm.cancelExclusiveReads()
            vm.onSceneEntered()

            vm.awaitState { it.primaryAsset?.name == "demo-windows.zip" }
        }
    }

    @Test
    fun cutOffLoadOfFailedSectionsStartsAgainOnReturn() {
        val secondEntered = CompletableDeferred<Unit>()
        val vm = createViewModel(details = releasesFailThenHangThenLoad(secondEntered))
        onLoadedPage(vm) {
            assertEquals(SectionsLoadPhase.Failed, vm.state.value.sectionsLoad.phase)
            vm.onAction(DetailsAction.LoadDeferredSections)
            withTimeout(TIMEOUT_MS) { secondEntered.await() }

            vm.cancelExclusiveReads()
            vm.onSceneEntered()

            val loaded = vm.awaitState { it.sectionsLoad.phase == SectionsLoadPhase.Loaded }
            assertEquals(1, loaded.allReleases.size)
        }
    }

    @Test
    fun cutOffRetryKeepsTheFailureAndStartsAgainOnReturn() {
        val secondEntered = CompletableDeferred<Unit>()
        val vm = createViewModel(details = releasesFailThenHangThenLoad(secondEntered))
        onLoadedPage(vm) {
            vm.onAction(DetailsAction.RetryReleases)
            withTimeout(TIMEOUT_MS) { secondEntered.await() }
            vm.awaitState { it.isRetryingReleases }

            vm.cancelExclusiveReads()
            val left = vm.awaitState { !it.isRetryingReleases }
            assertTrue(left.releasesLoadFailed, "A cut-off retry must not look like an app without releases")

            vm.onSceneEntered()
            vm.awaitState { it.allReleases.isNotEmpty() && !it.releasesLoadFailed }
        }
    }

    @Test
    fun retryKeepsTheFilePickedInThePreview() {
        val picked = CompletableDeferred<Unit>()
        val universal = asset(2L, "demo-universal.apk")
        val preview = release(asset(1L, "demo-arm64.apk"), universal)
        val vm =
            createViewModel(
                details =
                    FakeDetails(
                        onGetLatest = { preview },
                        onGetReleases = { attempt ->
                            if (attempt == 1) {
                                picked.await()
                                error("no connection")
                            }
                            listOf(preview)
                        },
                    ),
            )
        runBlocking<Unit> {
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.awaitState { it.primaryAsset?.name == "demo-arm64.apk" }
                vm.onAction(DetailsAction.SelectDownloadAsset(universal))
                picked.complete(Unit)
                vm.awaitState { it.releasesLoadFailed }

                vm.onAction(DetailsAction.RetryReleases)

                val loaded = vm.awaitState { it.allReleases.isNotEmpty() }
                assertEquals("demo-universal.apk", loaded.primaryAsset?.name)
            } finally {
                collectJob.cancel()
            }
        }
    }

    private fun releasesFailThenHangThenLoad(secondEntered: CompletableDeferred<Unit>) =
        FakeDetails(
            onGetReleases = { attempt ->
                when (attempt) {
                    1 -> {
                        error("no connection")
                    }

                    2 -> {
                        secondEntered.complete(Unit)
                        awaitCancellation()
                    }

                    else -> {
                        listOf(release(asset(1L, "demo-arm64.apk")))
                    }
                }
            },
        )

    private fun onLoadedPage(
        vm: DetailsViewModel,
        block: suspend () -> Unit,
    ) = runBlocking<Unit> {
        val collectJob = launch { vm.state.collect {} }
        try {
            vm.awaitState { it.readmeMarkdown != null && !it.isLoading && !it.areSectionsPending }
            block()
        } finally {
            collectJob.cancel()
        }
    }

    // In a test the page can finish loading before its listeners have started, and they miss any earlier change.
    private suspend fun awaitListener(subscriptions: StateFlow<Int>) {
        withTimeout(TIMEOUT_MS) { subscriptions.first { it > 0 } }
    }

    private suspend fun DetailsViewModel.awaitState(predicate: (DetailsState) -> Boolean): DetailsState =
        withTimeout(TIMEOUT_MS) { state.first { predicate(it) } }

    private class CountingReviews : ReviewsRepository by proxyStub(ReviewsRepository::class.java) {
        val calls = AtomicInteger(0)
        override val changes = MutableSharedFlow<ReviewTarget>(extraBufferCapacity = 1)

        override suspend fun getReviews(
            target: ReviewTarget,
            sort: ReviewSort,
            rating: Int?,
            page: Int,
        ): Result<ReviewsPage> =
            Result.success(
                ReviewsPage(
                    summary = RatingSummary(average = 4.0, count = calls.incrementAndGet(), histogram = emptyMap()),
                    reviews = emptyList(),
                    page = page,
                    hasMore = false,
                ),
            )
    }

    private class FakeDetails(
        private val onGetLatest: suspend () -> GithubRelease? = { null },
        private val onGetCached: suspend () -> CachedReleases? = { null },
        private val onGetStats: suspend () -> RepoStats = { STATS },
        private val onGetWindowsZip: suspend () -> Result<WindowsZip?> = { Result.success(null) },
        private val onGetReleases: suspend (attempt: Int) -> List<GithubRelease> = { listOf(release(asset(1L, "demo-arm64.apk"))) },
    ) : DetailsRepository by proxyStub(DetailsRepository::class.java) {
        private val releaseCalls = AtomicInteger(0)
        val calls = AtomicInteger(0)

        override suspend fun getRepositoryByOwnerAndName(
            owner: String,
            name: String,
            sourceHost: String?,
        ): GithubRepoSummary = counted { REPO }

        override suspend fun refreshRepository(
            owner: String,
            name: String,
        ): GithubRepoSummary = counted { REPO }

        override suspend fun getCachedReleases(
            owner: String,
            repo: String,
            sourceHost: String?,
        ): CachedReleases? = onGetCached()

        override suspend fun getLatestPublishedRelease(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
        ): GithubRelease? = counted { onGetLatest() }

        override suspend fun getAllReleases(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
            bypassCache: Boolean,
            allowStale: Boolean,
            preferDirectSource: Boolean,
        ): List<GithubRelease> = counted { onGetReleases(releaseCalls.incrementAndGet()) }

        override suspend fun getWindowsZip(
            owner: String,
            repo: String,
        ): Result<WindowsZip?> = counted { onGetWindowsZip() }

        override suspend fun getReadme(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
        ): Triple<ReadmeContent, LanguageCode?, ReadmePath> = counted { Triple("# Readme", "en", "README.md") }

        override suspend fun getRepoStats(
            owner: String,
            repo: String,
            sourceHost: String?,
        ): RepoStats = counted { onGetStats() }

        private suspend fun <T> counted(read: suspend () -> T): T {
            calls.incrementAndGet()
            return read()
        }
    }

    private fun createViewModel(
        details: DetailsRepository = FakeDetails(),
        reviews: ReviewsRepository = CountingReviews(),
        platform: Platform = Platform.ANDROID,
        autoTranslate: Flow<Boolean> = flowOf(false),
        onTranslate: suspend (text: String, language: String) -> String = { text, _ -> text },
    ): DetailsViewModel {
        val packageMonitor = proxyStub(PackageMonitor::class.java)
        val installedApps =
            object : InstalledAppsRepository by proxyStub(InstalledAppsRepository::class.java) {
                override suspend fun getAppsByRepoId(repoId: Long): List<InstalledApp> = emptyList()
            }
        val logger = proxyStub(KomiStoreLogger::class.java)
        val vm =
            DetailsViewModel(
                repositoryId = REPO.id,
                ownerParam = REPO.owner.login,
                repoParam = REPO.name,
                sourceHostParam = null,
                detailsRepository = details,
                installer = stubInstaller(),
                platform = platform,
                helper = proxyStub(BrowserHelper::class.java),
                shareManager = proxyStub(ShareManager::class.java),
                installedAppsRepository = installedApps,
                favouritesRepository = stubFavourites(),
                starredRepository = stubStarred(),
                packageMonitor = packageMonitor,
                syncInstalledAppsUseCase = SyncInstalledAppsUseCase(packageMonitor, installedApps, platform, logger),
                translationRepository = stubTranslations(onTranslate),
                logger = logger,
                isComingFromUpdate = false,
                tweaksRepository = stubTweaks(autoTranslate),
                seenReposRepository = proxyStub(SeenReposRepository::class.java),
                installationManager = proxyStub(InstallationManager::class.java),
                attestationVerifier = proxyStub(AttestationVerifier::class.java),
                downloadOrchestrator = stubDownloads(),
                externalImportRepository = proxyStub(ExternalImportRepository::class.java),
                apkInspector = proxyStub(ApkInspector::class.java),
                systemInstallSerializer = proxyStub(SystemInstallSerializer::class.java),
                userSessionRepository = stubSession(),
                reviewsRepository = reviews,
                appScope = appScope,
            )
        return attachToStore(vm)
    }

    private fun attachToStore(vm: DetailsViewModel): DetailsViewModel {
        val factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(
                    modelClass: KClass<T>,
                    extras: CreationExtras,
                ): T = vm as T
            }
        return ViewModelProvider.create(store, factory)[DetailsViewModel::class]
    }

    private fun stubFavourites(): FavouritesRepository =
        object : FavouritesRepository by proxyStub(FavouritesRepository::class.java) {
            override suspend fun isFavoriteSync(repoId: Long): Boolean = false
        }

    private fun stubStarred(): StarredRepository =
        object : StarredRepository by proxyStub(StarredRepository::class.java) {
            override suspend fun isStarred(repoId: Long): Boolean = false
        }

    private fun stubSession(): UserSessionRepository =
        object : UserSessionRepository by proxyStub(UserSessionRepository::class.java) {
            override suspend fun isCurrentlyUserLoggedIn(): Boolean = false
        }

    private fun stubDownloads(): DownloadOrchestrator =
        object : DownloadOrchestrator by proxyStub(DownloadOrchestrator::class.java) {
            override val downloads: StateFlow<Map<String, OrchestratedDownload>> = MutableStateFlow(emptyMap())
        }

    private fun stubTweaks(autoTranslate: Flow<Boolean>): TweaksRepository =
        object : TweaksRepository by proxyStub(TweaksRepository::class.java) {
            override fun getAutoTranslateEnabled(): Flow<Boolean> = autoTranslate

            override fun getAutoTranslateTargetLang(): Flow<String?> = flowOf("de")

            override fun getAppLanguage(): Flow<String?> = flowOf(null)

            override fun getDetailAutoLoadSections(): Flow<Boolean> = flowOf(true)

            override fun getApkInspectCoachmarkShown(): Flow<Boolean> = flowOf(true)

            override fun getChannelChipCoachmarkShown(): Flow<Boolean> = flowOf(true)
        }

    private fun stubTranslations(onTranslate: suspend (text: String, language: String) -> String): TranslationRepository =
        object : TranslationRepository {
            override suspend fun translate(
                text: String,
                targetLanguage: String,
                sourceLanguage: String,
            ): TranslationResult = TranslationResult(onTranslate(text, targetLanguage), "en")

            override fun getDeviceLanguageCode(): String = "en"
        }

    private fun stubInstaller(): Installer =
        Proxy.newProxyInstance(
            Installer::class.java.classLoader,
            arrayOf(Installer::class.java),
        ) { _, method, args ->
            when (method.name) {
                "detectSystemArchitecture" -> SystemArchitecture.AARCH64
                "isAssetInstallable" -> (args?.firstOrNull() as? String)?.endsWith(".apk") == true
                "choosePrimaryAsset" -> (args?.firstOrNull() as? List<*>)?.firstOrNull()
                "isObtainiumInstalled", "isAppManagerInstalled" -> false
                else -> null
            }
        } as Installer

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val SETTLE_MS = 100L

        val STATS = RepoStats(stars = 42, forks = 7, openIssues = 3)

        val REPO =
            GithubRepoSummary(
                id = 100L,
                name = "demo-app",
                fullName = "acme/demo-app",
                owner = GithubUser(id = 1L, login = "acme", avatarUrl = "", htmlUrl = ""),
                description = "Demo repository",
                defaultBranch = "main",
                htmlUrl = "https://github.com/acme/demo-app",
                stargazersCount = 42,
                forksCount = 7,
                language = "Kotlin",
                topics = emptyList(),
                releasesUrl = "",
                updatedAt = "2026-01-01T00:00:00Z",
            )

        fun asset(
            id: Long,
            name: String,
        ): GithubAsset =
            GithubAsset(
                id = id,
                name = name,
                contentType = "application/octet-stream",
                size = 1_024L,
                downloadUrl = "https://example.com/$name",
            )

        fun release(vararg assets: GithubAsset): GithubRelease =
            GithubRelease(
                id = 10L,
                tagName = "v1.0.0",
                name = "v1.0.0",
                publishedAt = "2026-01-01T00:00:00Z",
                description = "Notes",
                assets = assets.toList(),
                tarballUrl = "",
                zipballUrl = "",
                htmlUrl = "https://github.com/acme/demo-app/releases/tag/v1.0.0",
            )

        fun <T : Any> proxyStub(clazz: Class<T>): T =
            clazz.cast(
                Proxy.newProxyInstance(clazz.classLoader, arrayOf<Class<*>>(clazz)) { _, method, _ ->
                    if (method.returnType == Flow::class.java) emptyFlow<Any>() else null
                },
            )
    }
}
