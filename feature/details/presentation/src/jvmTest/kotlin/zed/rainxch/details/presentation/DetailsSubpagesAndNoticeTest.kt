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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.helpers.BrowserHelper
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.model.account.github.GithubUserProfile
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.ReviewsRepository
import zed.rainxch.core.domain.repository.SeenReposRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.GatewayStatusObserver
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.core.domain.system.ApkInspector
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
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
import zed.rainxch.details.presentation.about.DetailsAboutViewModel
import zed.rainxch.details.presentation.markdownviewer.MarkdownViewerViewModel
import zed.rainxch.details.presentation.whatsnew.DetailsWhatsNewAction
import zed.rainxch.details.presentation.whatsnew.DetailsWhatsNewViewModel
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LongMethod", "CyclomaticComplexMethod")
class DetailsSubpagesAndNoticeTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        appScope.cancel()
    }

    private open class StubDetailsRepository(
        private val onGetRepo: suspend () -> GithubRepoSummary = { sampleRepo() },
        private val onGetReadme: suspend () -> Triple<ReadmeContent, LanguageCode?, ReadmePath>? = {
            Triple("# Hello", "en", "README.md")
        },
        private val onGetAllReleases: suspend () -> List<GithubRelease> = { emptyList() },
        private val onFetchRawMarkdown: suspend (String) -> String? = { "# Doc" },
    ) : DetailsRepository {
        override suspend fun getRepositoryById(id: Long): GithubRepoSummary = onGetRepo()

        override suspend fun getRepositoryByOwnerAndName(
            owner: String,
            name: String,
            sourceHost: String?,
        ): GithubRepoSummary = onGetRepo()

        override suspend fun refreshRepository(
            owner: String,
            name: String,
        ): GithubRepoSummary = onGetRepo()

        override suspend fun getLatestPublishedRelease(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
        ): GithubRelease? = null

        override suspend fun getAllReleases(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
            bypassCache: Boolean,
            allowStale: Boolean,
            preferDirectSource: Boolean,
        ): List<GithubRelease> = onGetAllReleases()

        override suspend fun getWindowsZip(
            owner: String,
            repo: String,
        ): Result<WindowsZip?> = Result.success(null)

        override suspend fun getCachedReleases(
            owner: String,
            repo: String,
            sourceHost: String?,
        ): CachedReleases? = null

        override suspend fun getReadme(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
        ): Triple<ReadmeContent, LanguageCode?, ReadmePath>? = onGetReadme()

        override suspend fun getRepoStats(
            owner: String,
            repo: String,
            sourceHost: String?,
        ): RepoStats = RepoStats(0, 0, 0)

        override suspend fun getUserProfile(username: String): GithubUserProfile = throw UnsupportedOperationException()

        override suspend fun checkAttestations(
            owner: String,
            repo: String,
            sha256Digest: String,
        ): Boolean = false

        override suspend fun fetchRawMarkdown(url: String): String? = onFetchRawMarkdown(url)
    }

    private class StubTranslationRepository(
        private val onTranslate: suspend (String, String) -> TranslationResult = { text, lang ->
            TranslationResult(translatedText = "[$lang]$text", detectedSourceLanguage = "en")
        },
    ) : TranslationRepository {
        override suspend fun translate(
            text: String,
            targetLanguage: String,
            sourceLanguage: String,
        ): TranslationResult = onTranslate(text, targetLanguage)

        override fun getDeviceLanguageCode(): String = "en"
    }

    @Test
    fun aboutViewModelRetryAndTranslateCancelPreviousJobWithoutSwallowingCancellation() =
        runBlocking {
            val loadCalls = AtomicInteger(0)
            val firstLoadEntered = CompletableDeferred<Unit>()
            val firstLoadCancelled = CompletableDeferred<Boolean>()
            val translateCalls = AtomicInteger(0)
            val firstTranslateEntered = CompletableDeferred<Unit>()
            val firstTranslateCancelled = CompletableDeferred<Boolean>()

            val detailsRepo =
                StubDetailsRepository(
                    onGetReadme = {
                        val call = loadCalls.incrementAndGet()
                        if (call == 1) {
                            firstLoadEntered.complete(Unit)
                            try {
                                delay(60_000L)
                            } catch (e: CancellationException) {
                                firstLoadCancelled.complete(true)
                                throw e
                            }
                        }
                        Triple("# Readme body", "en", "README.md")
                    },
                )
            val translationRepo =
                StubTranslationRepository(
                    onTranslate = { _, lang ->
                        val call = translateCalls.incrementAndGet()
                        if (call == 1) {
                            firstTranslateEntered.complete(Unit)
                            try {
                                delay(60_000L)
                            } catch (e: CancellationException) {
                                firstTranslateCancelled.complete(true)
                                throw e
                            }
                        }
                        TranslationResult(translatedText = "translated-$lang", detectedSourceLanguage = "en")
                    },
                )

            val vm = DetailsAboutViewModel(1L, "acme", "app", null, detailsRepo, translationRepo)
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) { firstLoadEntered.await() }
                vm.retry()
                assertTrue(withTimeout(5_000L) { firstLoadCancelled.await() })
                withTimeout(5_000L) {
                    while (vm.state.value.isLoading ||
                        vm.state.value.readmeMarkdown
                            .isBlank()
                    ) {
                        delay(10L)
                    }
                }
                assertNull(vm.state.value.errorMessage)

                vm.translate("zh")
                withTimeout(5_000L) { firstTranslateEntered.await() }
                vm.translate("ja")
                assertTrue(withTimeout(5_000L) { firstTranslateCancelled.await() })
                withTimeout(5_000L) {
                    while (vm.state.value.translation.isTranslating) delay(10L)
                }
                assertNull(vm.state.value.translation.error)
                assertEquals("translated-ja", vm.state.value.translation.translatedText)
            } finally {
                store.clear()
            }
        }

    @Test
    fun whatsNewAndMarkdownViewerCancelPreviousJobsCleanlyOnRetry() =
        runBlocking {
            val whatsNewCalls = AtomicInteger(0)
            val whatsNewEntered = CompletableDeferred<Unit>()
            val whatsNewCancelled = CompletableDeferred<Boolean>()
            val mdCalls = AtomicInteger(0)
            val mdEntered = CompletableDeferred<Unit>()
            val mdCancelled = CompletableDeferred<Boolean>()

            val detailsRepo =
                StubDetailsRepository(
                    onGetAllReleases = {
                        val call = whatsNewCalls.incrementAndGet()
                        if (call == 1) {
                            whatsNewEntered.complete(Unit)
                            try {
                                delay(60_000L)
                            } catch (e: CancellationException) {
                                whatsNewCancelled.complete(true)
                                throw e
                            }
                        }
                        listOf(
                            GithubRelease(
                                id = 1L,
                                name = "v1.0.0",
                                tagName = "v1.0.0",
                                author = GithubUser(1L, "acme", "https://example.invalid/a.png", "https://github.com/acme"),
                                publishedAt = "2026-01-01T00:00:00Z",
                                description = "Initial release",
                                assets = emptyList(),
                                tarballUrl = "",
                                zipballUrl = "",
                                htmlUrl = "https://github.com/acme/app/releases/tag/v1.0.0",
                            ),
                        )
                    },
                    onFetchRawMarkdown = {
                        val call = mdCalls.incrementAndGet()
                        if (call == 1) {
                            mdEntered.complete(Unit)
                            try {
                                delay(60_000L)
                            } catch (e: CancellationException) {
                                mdCancelled.complete(true)
                                throw e
                            }
                        }
                        "# Fresh Doc"
                    },
                )
            val translationRepo = StubTranslationRepository()

            val whatsNewVm = DetailsWhatsNewViewModel(1L, "acme", "app", null, detailsRepo, translationRepo)
            val whatsNewStore = attachToStore(whatsNewVm)
            val mdVm = MarkdownViewerViewModel("https://example.invalid/CHANGELOG.md", detailsRepo, translationRepo)
            val mdStore = attachToStore(mdVm)
            try {
                withTimeout(5_000L) { whatsNewEntered.await() }
                whatsNewVm.onAction(DetailsWhatsNewAction.Retry)
                assertTrue(withTimeout(5_000L) { whatsNewCancelled.await() })
                withTimeout(5_000L) {
                    while (whatsNewVm.state.value.isLoading) delay(10L)
                }
                assertNull(whatsNewVm.state.value.loadError)
                assertEquals(1, whatsNewVm.state.value.releases.size)

                withTimeout(5_000L) { mdEntered.await() }
                mdVm.retry()
                assertTrue(withTimeout(5_000L) { mdCancelled.await() })
                withTimeout(5_000L) {
                    while (mdVm.state.value.isLoading) delay(10L)
                }
                assertNull(mdVm.state.value.errorMessage)
                assertEquals("# Fresh Doc", mdVm.state.value.markdown)
            } finally {
                whatsNewStore.clear()
                mdStore.clear()
            }
        }

    @Test
    fun detailsViewModelSurfacesAuthRequiredAndCooldownNoticesAndClearsOnRecovery() =
        runBlocking {
            val statusFlow = MutableStateFlow(GatewayUiStatus(isAnonymousDirectRestricted = true))
            val observer =
                object : GatewayStatusObserver {
                    override val statusFlow: StateFlow<GatewayUiStatus> = statusFlow
                }

            var throwAuth = true
            val detailsRepo =
                StubDetailsRepository(
                    onGetRepo = {
                        if (throwAuth) {
                            throw GatewayAccessDeniedException(
                                notice = GatewayAccessNotice.AuthRequired,
                                failureCode = FailureCode.AuthRequired,
                            )
                        } else {
                            throw GatewayAccessDeniedException(
                                notice = GatewayAccessNotice.CooldownActive(remainingMs = 5_000L),
                                failureCode = FailureCode.CooldownActive,
                            )
                        }
                    },
                )

            val loggedInFlow = MutableStateFlow(false)
            val vm = createDetailsViewModel(detailsRepo, observer, loggedInFlow)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice !is GatewayAccessNotice.AuthRequired) delay(10L)
                }
                assertEquals(GatewayAccessNotice.AuthRequired, vm.state.value.accessNotice)

                // A visible page would load again at once and get the same notice back.
                vm.cancelExclusiveReads()
                loggedInFlow.value = true
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice != null) delay(10L)
                }
                assertNull(vm.state.value.accessNotice)

                loggedInFlow.value = false
                vm.onAction(DetailsAction.Retry)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice !is GatewayAccessNotice.AuthRequired) delay(10L)
                }

                statusFlow.value = GatewayUiStatus(isAnonymousDirectRestricted = false)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice != null) delay(10L)
                }
                assertNull(vm.state.value.accessNotice)

                throwAuth = false
                statusFlow.value = GatewayUiStatus(activeCooldowns = 1)
                vm.onAction(DetailsAction.Retry)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice !is GatewayAccessNotice.CooldownActive) delay(10L)
                }
                val cooldown = assertIs<GatewayAccessNotice.CooldownActive>(vm.state.value.accessNotice)
                assertEquals(5_000L, cooldown.remainingMs)

                statusFlow.value = GatewayUiStatus(activeCooldowns = 0)
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice != null) delay(10L)
                }
                assertNull(vm.state.value.accessNotice)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun pageWithTheSignInNoticeLoadsOnReturnFromSigningIn() =
        runBlocking {
            val loggedInFlow = MutableStateFlow(false)
            val vm = createDetailsViewModel(deniedUntilSignedIn(loggedInFlow), idleObserver(), loggedInFlow)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice != GatewayAccessNotice.AuthRequired) delay(10L)
                }
                vm.cancelExclusiveReads()
                loggedInFlow.value = true
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice != null) delay(10L)
                }
                assertNull(vm.state.value.repository, "Nothing may load while another screen covers the page")

                vm.onSceneEntered()
                withTimeout(5_000L) {
                    while (vm.state.value.repository == null) delay(10L)
                }
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun visiblePageWithTheSignInNoticeLoadsWhenTheSignInArrives() =
        runBlocking {
            val loggedInFlow = MutableStateFlow(false)
            val vm = createDetailsViewModel(deniedUntilSignedIn(loggedInFlow), idleObserver(), loggedInFlow)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.onSceneEntered()
                withTimeout(5_000L) {
                    while (vm.state.value.accessNotice != GatewayAccessNotice.AuthRequired) delay(10L)
                }
                // The first load has to be over before the sign-in arrives.
                delay(100L)
                loggedInFlow.value = true
                withTimeout(5_000L) {
                    while (vm.state.value.repository == null) delay(10L)
                }
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    private fun deniedUntilSignedIn(loggedInFlow: StateFlow<Boolean>) =
        StubDetailsRepository(
            onGetRepo = {
                if (!loggedInFlow.value) {
                    throw GatewayAccessDeniedException(
                        notice = GatewayAccessNotice.AuthRequired,
                        failureCode = FailureCode.AuthRequired,
                    )
                }
                sampleRepo()
            },
        )

    private fun idleObserver() =
        object : GatewayStatusObserver {
            override val statusFlow: StateFlow<GatewayUiStatus> =
                MutableStateFlow(GatewayUiStatus(isAnonymousDirectRestricted = true))
        }

    private fun createDetailsViewModel(
        detailsRepo: DetailsRepository,
        observer: GatewayStatusObserver,
        loggedInFlow: MutableStateFlow<Boolean> = MutableStateFlow(false),
    ): DetailsViewModel {
        val installedRepo =
            Proxy.newProxyInstance(
                InstalledAppsRepository::class.java.classLoader,
                arrayOf(InstalledAppsRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAllInstalledApps" -> flowOf(emptyList<InstalledApp>())
                    "getAppByRepoIdFlow" -> flowOf<InstalledApp?>(null)
                    else -> null
                }
            } as InstalledAppsRepository

        val favRepo =
            Proxy.newProxyInstance(
                FavouritesRepository::class.java.classLoader,
                arrayOf(FavouritesRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "isFavorite" -> flowOf(false)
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
                    "isStarred" -> false
                    else -> null
                }
            } as StarredRepository

        val tweaksRepo =
            Proxy.newProxyInstance(
                TweaksRepository::class.java.classLoader,
                arrayOf(TweaksRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAutoTranslateEnabled" -> flowOf(false)
                    "getShowPreReleases" -> flowOf(false)
                    "getDetailAutoLoadSections" -> flowOf(true)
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

        val externalImportRepo =
            Proxy.newProxyInstance(
                ExternalImportRepository::class.java.classLoader,
                arrayOf(ExternalImportRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "pendingCandidateCountFlow" -> flowOf(0)
                    else -> null
                }
            } as ExternalImportRepository

        val reviewsRepo =
            Proxy.newProxyInstance(
                ReviewsRepository::class.java.classLoader,
                arrayOf(ReviewsRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getChanges" -> emptyFlow<Any>()
                    else -> Result.failure<Any>(UnsupportedOperationException())
                }
            } as ReviewsRepository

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

        val orchestrator =
            object : DownloadOrchestrator {
                override val downloads: StateFlow<Map<String, OrchestratedDownload>> = MutableStateFlow(emptyMap())

                override fun observe(packageName: String): Flow<OrchestratedDownload?> = MutableStateFlow(null)

                override suspend fun enqueue(spec: DownloadSpec): String = spec.packageName

                override suspend fun downgradeToDeferred(packageName: String) = Unit

                override suspend fun cancel(packageName: String) = Unit

                override suspend fun resume(packageName: String) = Unit

                override suspend fun retry(packageName: String) = Unit

                override suspend fun discard(packageName: String) = Unit

                override suspend fun installPending(packageName: String) = null

                override fun dismiss(packageName: String) = Unit
            }

        val packageMonitor =
            object : PackageMonitor {
                override suspend fun isPackageInstalled(packageName: String): Boolean = false

                override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? = null

                override suspend fun getAllInstalledPackageNames(): Set<String> = emptySet()

                override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

                override fun canEnumerateInstalledPackages(): Boolean = true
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

        val serializer =
            object : SystemInstallSerializer {
                override suspend fun awaitFreeAndMarkPending(
                    packageName: String,
                    timeoutMs: Long,
                ) = Unit

                override fun markCompleted(packageName: String) = Unit

                override fun onAppResumed() = Unit
            }

        val installer =
            Proxy.newProxyInstance(
                Installer::class.java.classLoader,
                arrayOf(Installer::class.java),
            ) { _, _, _ -> null } as Installer
        val browserHelper =
            Proxy.newProxyInstance(
                BrowserHelper::class.java.classLoader,
                arrayOf(BrowserHelper::class.java),
            ) { _, _, _ -> Unit } as BrowserHelper
        val shareManager =
            Proxy.newProxyInstance(
                ShareManager::class.java.classLoader,
                arrayOf(ShareManager::class.java),
            ) { _, _, _ -> Unit } as ShareManager
        val installationManager =
            Proxy.newProxyInstance(
                InstallationManager::class.java.classLoader,
                arrayOf(InstallationManager::class.java),
            ) { _, _, _ -> null } as InstallationManager
        val attestationVerifier =
            Proxy.newProxyInstance(
                AttestationVerifier::class.java.classLoader,
                arrayOf(AttestationVerifier::class.java),
            ) { _, _, _ -> null } as AttestationVerifier
        val apkInspector =
            Proxy.newProxyInstance(
                ApkInspector::class.java.classLoader,
                arrayOf(ApkInspector::class.java),
            ) { _, _, _ -> null } as ApkInspector

        return DetailsViewModel(
            repositoryId = 42L,
            ownerParam = "acme",
            repoParam = "app",
            sourceHostParam = null,
            detailsRepository = detailsRepo,
            installer = installer,
            platform = Platform.ANDROID,
            helper = browserHelper,
            shareManager = shareManager,
            installedAppsRepository = installedRepo,
            favouritesRepository = favRepo,
            starredRepository = starredRepo,
            packageMonitor = packageMonitor,
            syncInstalledAppsUseCase = SyncInstalledAppsUseCase(packageMonitor, installedRepo, Platform.ANDROID, logger),
            translationRepository = StubTranslationRepository(),
            logger = logger,
            isComingFromUpdate = false,
            tweaksRepository = tweaksRepo,
            seenReposRepository = seenRepo,
            installationManager = installationManager,
            attestationVerifier = attestationVerifier,
            downloadOrchestrator = orchestrator,
            externalImportRepository = externalImportRepo,
            apkInspector = apkInspector,
            systemInstallSerializer = serializer,
            userSessionRepository = sessionRepo,
            reviewsRepository = reviewsRepo,
            appScope = appScope,
            packageNameParam = null,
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

    private companion object {
        fun sampleRepo(): GithubRepoSummary =
            GithubRepoSummary(
                id = 42L,
                name = "app",
                fullName = "acme/app",
                owner = GithubUser(1L, "acme", "https://example.invalid/a.png", "https://github.com/acme"),
                description = "demo",
                defaultBranch = "main",
                htmlUrl = "https://github.com/acme/app",
                stargazersCount = 10,
                forksCount = 1,
                language = "Kotlin",
                topics = emptyList(),
                releasesUrl = "",
                updatedAt = "2026-01-01T00:00:00Z",
            )
    }
}
