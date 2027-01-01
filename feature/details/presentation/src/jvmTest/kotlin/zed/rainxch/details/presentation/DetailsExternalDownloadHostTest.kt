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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.helpers.BrowserHelper
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.model.account.github.GithubUserProfile
import zed.rainxch.core.domain.model.apk.ApkInspection
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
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
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import zed.rainxch.details.domain.model.ApkValidationResult
import zed.rainxch.details.domain.model.CachedReleases
import zed.rainxch.details.domain.model.FingerprintCheckResult
import zed.rainxch.details.domain.model.RepoStats
import zed.rainxch.details.domain.model.SaveInstalledAppParams
import zed.rainxch.details.domain.model.TranslationResult
import zed.rainxch.details.domain.model.UpdateInstalledAppParams
import zed.rainxch.details.domain.repository.DetailsRepository
import zed.rainxch.details.domain.repository.LanguageCode
import zed.rainxch.details.domain.repository.ReadmeContent
import zed.rainxch.details.domain.repository.ReadmePath
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.domain.system.AttestationVerifier
import zed.rainxch.details.domain.system.InstallationManager
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import zed.rainxch.details.presentation.model.DownloadStage as DetailsDownloadStage

class DetailsExternalDownloadHostTest {
    @Test
    fun externalAppInstallEnqueuesIntoOrchestratorAndSurvivesLeavingDetailsPage() =
        runBlocking {
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val orchestrator = RecordingExternalOrchestrator()
            val vm = createDetailsViewModel(orchestrator = orchestrator, appScope = appScope)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    vm.state.first { it.primaryAsset != null && it.selectedRelease != null && it.repository != null }
                }

                vm.onAction(DetailsAction.InstallWithExternalApp)
                val enqueued = withTimeout(5_000L) { orchestrator.enqueuedSignal.await() }
                assertEquals(InstallPolicy.ExternalHandoff, enqueued.installPolicy)
                assertEquals("app-arm64.apk", enqueued.asset.name)

                // Leaving Details clears the ViewModelStore; orchestrator download must NOT be canceled.
                store.clear()
                delay(80L)
                assertTrue(
                    orchestrator.cancelledPackages.isEmpty(),
                    "Leaving Details must not cancel an orchestrator-hosted external download",
                )
            } finally {
                collectJob.cancel()
                appScope.cancel()
            }
        }

    @Test
    fun explicitPauseActionCancelsHostedExternalDownloadInOrchestrator() =
        runBlocking {
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val orchestrator = RecordingExternalOrchestrator()
            val vm = createDetailsViewModel(orchestrator = orchestrator, appScope = appScope)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    vm.state.first { it.primaryAsset != null && it.selectedRelease != null && it.repository != null }
                }

                vm.onAction(DetailsAction.OpenInAppManager)
                val enqueued = withTimeout(5_000L) { orchestrator.enqueuedSignal.await() }
                assertEquals(InstallPolicy.ExternalHandoff, enqueued.installPolicy)

                vm.onAction(DetailsAction.PauseDownload)
                val canceledPkg = withTimeout(5_000L) { orchestrator.cancelSignal.await() }
                assertEquals(enqueued.packageName, canceledPkg)
            } finally {
                collectJob.cancel()
                store.clear()
                appScope.cancel()
            }
        }

    @Test
    @Suppress("LongMethod")
    fun signingKeyWarningResetsStageToIdleAndDismissOrOverrideClearsOrchestrator() =
        runBlocking {
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val orchestrator = RecordingExternalOrchestrator()
            val installEntered = CompletableDeferred<Unit>()
            val releaseInstall = CompletableDeferred<Unit>()
            val apkInfo =
                ApkPackageInfo(
                    packageName = "com.acme.app",
                    versionName = "1.0.0",
                    versionCode = 100L,
                    appName = "Acme App",
                    signingFingerprint = "new-fp",
                )
            val existingApp = sampleInstalledApp()
            val installManager =
                object : InstallationManager {
                    override suspend fun validateApk(
                        filePath: String,
                        isUpdate: Boolean,
                        trackedPackageName: String?,
                    ): ApkValidationResult = ApkValidationResult.Valid(apkInfo)

                    override suspend fun checkSigningFingerprint(apkInfo: ApkPackageInfo): FingerprintCheckResult =
                        FingerprintCheckResult.Ok

                    override suspend fun saveNewInstalledApp(params: SaveInstalledAppParams): InstalledApp? = existingApp

                    override suspend fun updateInstalledAppVersion(params: UpdateInstalledAppParams) = Unit
                }
            val gatedInstaller =
                object : Installer by stubInstaller() {
                    override suspend fun isSupported(extOrMime: String): Boolean = true

                    override suspend fun ensurePermissionsOrThrow(extOrMime: String) = Unit

                    override suspend fun install(
                        filePath: String,
                        extOrMime: String,
                        allowUserActionPrompt: Boolean,
                    ): InstallOutcome {
                        installEntered.complete(Unit)
                        releaseInstall.await()
                        return InstallOutcome.COMPLETED
                    }
                }
            val vm =
                createDetailsViewModel(
                    orchestrator = orchestrator,
                    appScope = appScope,
                    installer = gatedInstaller,
                    installationManager = installManager,
                    existingInstalledApp = existingApp,
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    vm.state.first { it.primaryAsset != null && it.selectedRelease != null && it.repository != null }
                }

                // Trigger install -> orchestrator reaches AwaitingInstall -> signing key mismatch pops dialog.
                vm.onAction(DetailsAction.InstallPrimary)
                val enqueued = withTimeout(5_000L) { orchestrator.enqueuedSignal.await() }
                orchestrator.emitAwaitingInstall(enqueued.packageName, "/tmp/app-arm64.apk")

                withTimeout(5_000L) {
                    vm.state.first { it.signingKeyWarning != null }
                }
                assertNotNull(vm.state.value.signingKeyWarning)
                assertEquals(DetailsDownloadStage.IDLE, vm.state.value.downloadStage)
                assertFalse(vm.state.value.isDownloading)
                assertFalse(vm.state.value.isInstalling)
                assertTrue(
                    orchestrator.dismissedPackages.isEmpty(),
                    "Orchestrator entry must stay parked while signing key warning is displayed",
                )

                // User confirms override -> enters INSTALLING, then returns to IDLE and dismisses orchestrator.
                vm.onAction(DetailsAction.OnOverrideSigningKeyWarning)
                withTimeout(5_000L) { installEntered.await() }
                withTimeout(5_000L) {
                    vm.state.first { it.downloadStage == DetailsDownloadStage.INSTALLING }
                }
                assertTrue(vm.state.value.isInstalling)
                assertFalse(vm.state.value.isDownloading)

                releaseInstall.complete(Unit)
                withTimeout(5_000L) {
                    vm.state.first { it.downloadStage == DetailsDownloadStage.IDLE && it.signingKeyWarning == null }
                }
                assertNull(vm.state.value.signingKeyWarning)
                assertFalse(vm.state.value.isInstalling)
                assertFalse(vm.state.value.isDownloading)
                assertTrue(
                    enqueued.packageName in orchestrator.dismissedPackages ||
                        "com.acme.app" in orchestrator.dismissedPackages,
                    "Override install completion must dismiss parked orchestrator entry",
                )
            } finally {
                collectJob.cancel()
                store.clear()
                appScope.cancel()
            }
        }

    @Test
    fun updateTapOnRebuiltFileOfInstalledVersionStartsTheDownload() =
        runBlocking {
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val orchestrator = RecordingExternalOrchestrator()
            val release = sampleRelease()
            val vm =
                createDetailsViewModel(
                    orchestrator = orchestrator,
                    appScope = appScope,
                    existingInstalledApp = sampleInstalledApp().copy(installedAssetDigest = "sha256:" + "a".repeat(64)),
                    release = release.copy(assets = release.assets.map { it.copy(digest = "sha256:" + "b".repeat(64)) }),
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    vm.state.first { it.primaryAsset != null && it.selectedRelease != null && it.installedApp != null }
                }

                vm.onAction(DetailsAction.UpdateApp)

                val enqueued = withTimeout(5_000L) { orchestrator.enqueuedSignal.await() }
                assertEquals("app-arm64.apk", enqueued.asset.name)
            } finally {
                collectJob.cancel()
                store.clear()
                appScope.cancel()
            }
        }

    @Test
    fun installFromThePreviewWarnsAboutADowngradeLikeTheFullPage() =
        runBlocking {
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val orchestrator = RecordingExternalOrchestrator()
            val vm =
                createDetailsViewModel(
                    orchestrator = orchestrator,
                    appScope = appScope,
                    existingInstalledApp = sampleInstalledApp().copy(installedVersion = "v2.0.0", latestVersion = "v2.0.0"),
                    detailsRepository = previewOnlyDetailsRepo(sampleRelease()),
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { vm.state.first { it.primaryAsset != null } }
                assertTrue(vm.state.value.areSectionsPending)

                vm.onAction(DetailsAction.InstallPrimary)

                val warned = withTimeout(5_000L) { vm.state.first { it.downgradeWarning != null } }
                assertEquals("com.acme.app", warned.installedApp?.packageName)
                assertFalse(orchestrator.enqueuedSignal.isCompleted)
            } finally {
                collectJob.cancel()
                store.clear()
                appScope.cancel()
            }
        }

    @Test
    fun pauseFindsTheDownloadAfterTheInstalledAppBecameKnown() =
        runBlocking {
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val orchestrator = RecordingExternalOrchestrator()
            val installedApps = MutableStateFlow(emptyList<InstalledApp>())
            val vm =
                createDetailsViewModel(
                    orchestrator = orchestrator,
                    appScope = appScope,
                    installedApps = installedApps,
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    vm.state.first { it.primaryAsset != null && !it.areSectionsPending }
                }
                vm.onAction(DetailsAction.InstallPrimary)
                val enqueued = withTimeout(5_000L) { orchestrator.enqueuedSignal.await() }
                assertEquals("acme/app", enqueued.packageName)

                installedApps.value = listOf(sampleInstalledApp())
                withTimeout(5_000L) { vm.state.first { it.installedApp != null } }
                vm.onAction(DetailsAction.PauseDownload)

                assertEquals("acme/app", withTimeout(5_000L) { orchestrator.cancelSignal.await() })
            } finally {
                collectJob.cancel()
                store.clear()
                appScope.cancel()
            }
        }

    @Test
    fun closingTheSameAppInAnotherTabLeavesTheDownloadAlone() =
        runBlocking<Unit> {
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val orchestrator = RecordingExternalOrchestrator()
            val vm = createDetailsViewModel(orchestrator = orchestrator, appScope = appScope)
            val otherTab = createDetailsViewModel(orchestrator = orchestrator, appScope = appScope)
            val store = attachToStore(vm)
            val otherStore = attachToStore(otherTab)
            val collectJob =
                launch {
                    launch { vm.state.collect {} }
                    launch { otherTab.state.collect {} }
                }
            try {
                withTimeout(5_000L) {
                    vm.state.first { it.primaryAsset != null && !it.areSectionsPending }
                    otherTab.state.first { it.primaryAsset != null && !it.areSectionsPending }
                }
                vm.onAction(DetailsAction.InstallPrimary)
                val enqueued = withTimeout(5_000L) { orchestrator.enqueuedSignal.await() }

                otherStore.clear()
                delay(80L)
                assertFalse(orchestrator.deferredSignal.isCompleted, "The download belongs to the page in the first tab")

                store.clear()
                assertEquals(enqueued.packageName, withTimeout(5_000L) { orchestrator.deferredSignal.await() })
            } finally {
                collectJob.cancel()
                otherStore.clear()
                store.clear()
                appScope.cancel()
            }
        }

    private fun previewOnlyDetailsRepo(release: GithubRelease): DetailsRepository =
        object : DetailsRepository by stubDetailsRepo(sampleRepo(), release) {
            override suspend fun getLatestPublishedRelease(
                owner: String,
                repo: String,
                defaultBranch: String,
                sourceHost: String?,
            ): GithubRelease = release

            override suspend fun getAllReleases(
                owner: String,
                repo: String,
                defaultBranch: String,
                sourceHost: String?,
                bypassCache: Boolean,
                allowStale: Boolean,
                preferDirectSource: Boolean,
            ): List<GithubRelease> = awaitCancellation()
        }

    private fun createDetailsViewModel(
        orchestrator: DownloadOrchestrator,
        appScope: CoroutineScope,
        installer: Installer = stubInstaller(),
        installationManager: InstallationManager = proxyStub(InstallationManager::class.java),
        existingInstalledApp: InstalledApp? = null,
        installedApps: Flow<List<InstalledApp>> = emptyFlow(),
        release: GithubRelease = sampleRelease(),
        detailsRepository: DetailsRepository = stubDetailsRepo(sampleRepo(), release),
    ): DetailsViewModel {
        val installedRepo = stubInstalledAppsRepo(existingInstalledApp, installedApps)
        val packageMonitor = stubPackageMonitor()
        val logger = SilentDetailsLogger
        return DetailsViewModel(
            repositoryId = 42L,
            ownerParam = "acme",
            repoParam = "app",
            sourceHostParam = null,
            detailsRepository = detailsRepository,
            installer = installer,
            platform = Platform.ANDROID,
            helper = proxyStub(BrowserHelper::class.java),
            shareManager = proxyStub(ShareManager::class.java),
            installedAppsRepository = installedRepo,
            favouritesRepository =
                object : FavouritesRepository by proxyStub(FavouritesRepository::class.java) {
                    override fun isFavorite(repoId: Long): Flow<Boolean> = flowOf(false)
                },
            starredRepository =
                object : StarredRepository by proxyStub(StarredRepository::class.java) {
                    override suspend fun isStarred(repoId: Long): Boolean = false
                },
            packageMonitor = packageMonitor,
            syncInstalledAppsUseCase = SyncInstalledAppsUseCase(packageMonitor, installedRepo, Platform.ANDROID, logger),
            translationRepository = StubTranslationRepository,
            logger = logger,
            isComingFromUpdate = false,
            tweaksRepository = stubTweaksRepo(),
            seenReposRepository = proxyStub(SeenReposRepository::class.java),
            installationManager = installationManager,
            attestationVerifier = proxyStub(AttestationVerifier::class.java),
            downloadOrchestrator = orchestrator,
            externalImportRepository = proxyStub(ExternalImportRepository::class.java),
            apkInspector = StubApkInspector,
            systemInstallSerializer = StubInstallSerializer,
            userSessionRepository = StubSessionRepository,
            reviewsRepository = stubReviewsRepo(),
            appScope = appScope,
        )
    }

    private fun stubDetailsRepo(
        repo: GithubRepoSummary,
        release: GithubRelease,
    ): DetailsRepository =
        object : DetailsRepository by proxyStub(DetailsRepository::class.java) {
            override suspend fun getRepositoryById(id: Long): GithubRepoSummary = repo

            override suspend fun getRepositoryByOwnerAndName(
                owner: String,
                name: String,
                sourceHost: String?,
            ): GithubRepoSummary = repo

            override suspend fun getAllReleases(
                owner: String,
                repo: String,
                defaultBranch: String,
                sourceHost: String?,
                bypassCache: Boolean,
                allowStale: Boolean,
                preferDirectSource: Boolean,
            ): List<GithubRelease> = listOf(release)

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
            ): Triple<ReadmeContent, LanguageCode?, ReadmePath>? = null

            override suspend fun getRepoStats(
                owner: String,
                repo: String,
                sourceHost: String?,
            ): RepoStats = RepoStats(stars = 10, forks = 1, openIssues = 0)

            override suspend fun getUserProfile(username: String): GithubUserProfile =
                GithubUserProfile(
                    id = 1L,
                    login = username,
                    name = null,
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
        }

    private fun stubInstalledAppsRepo(
        existing: InstalledApp?,
        installedApps: Flow<List<InstalledApp>>,
    ): InstalledAppsRepository =
        object : InstalledAppsRepository by proxyStub(InstalledAppsRepository::class.java) {
            override fun getAppsByRepoIdAsFlow(repoId: Long): Flow<List<InstalledApp>> = installedApps

            override fun getAllInstalledApps(): Flow<List<InstalledApp>> = flowOf(listOfNotNull(existing))

            override suspend fun getAppByPackage(packageName: String): InstalledApp? = existing?.takeIf { it.packageName == packageName }

            override suspend fun getAppByRepoId(repoId: Long): InstalledApp? = existing?.takeIf { it.repoId == repoId }

            override suspend fun getAppsByRepoId(repoId: Long): List<InstalledApp> = listOfNotNull(existing?.takeIf { it.repoId == repoId })
        }

    private fun stubTweaksRepo(): TweaksRepository =
        object : TweaksRepository by proxyStub(TweaksRepository::class.java) {
            override fun getShowAllPlatforms(): Flow<Boolean> = flowOf(false)

            override fun getDetailAutoLoadSections(): Flow<Boolean> = flowOf(true)

            override fun getApkInspectCoachmarkShown(): Flow<Boolean> = flowOf(true)

            override fun getChannelChipCoachmarkShown(): Flow<Boolean> = flowOf(true)
        }

    private fun stubPackageMonitor(): PackageMonitor =
        object : PackageMonitor {
            override suspend fun isPackageInstalled(packageName: String): Boolean = false

            override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? = null

            override suspend fun getAllInstalledPackageNames(): Set<String> = emptySet()

            override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

            override fun canEnumerateInstalledPackages(): Boolean = true
        }

    private fun stubInstaller(): Installer =
        Proxy.newProxyInstance(
            Installer::class.java.classLoader,
            arrayOf(Installer::class.java),
        ) { _, method, args ->
            when (method.name) {
                "detectSystemArchitecture" -> SystemArchitecture.AARCH64
                "isAssetInstallable" -> true
                "choosePrimaryAsset" -> (args?.firstOrNull() as? List<*>)?.firstOrNull()
                "isObtainiumInstalled", "isAppManagerInstalled", "openApp" -> false
                else -> null
            }
        } as Installer

    private fun stubReviewsRepo(): ReviewsRepository =
        object : ReviewsRepository by proxyStub(ReviewsRepository::class.java) {
            override suspend fun getReviews(
                target: ReviewTarget,
                sort: ReviewSort,
                rating: Int?,
                page: Int,
            ): Result<ReviewsPage> =
                Result.success(
                    ReviewsPage(
                        summary = RatingSummary(average = null, count = 0, histogram = emptyMap()),
                        reviews = emptyList(),
                        page = page,
                        hasMore = false,
                    ),
                )
        }

    private object SilentDetailsLogger : KomiStoreLogger {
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

    private object StubSessionRepository : UserSessionRepository {
        override fun isUserLoggedIn(): Flow<Boolean> = flowOf(false)

        override fun getUser(): Flow<UserProfile?> = MutableStateFlow(null)

        override suspend fun isCurrentlyUserLoggedIn(): Boolean = false

        override val lastKnownSession: SessionSnapshot? = null

        override suspend fun primeSession() = Unit

        override fun clearLastKnownSession() = Unit

        override val sessionExpiredEvent = MutableSharedFlow<Unit>()

        override suspend fun notifySessionExpired(tokenKey: String?) = Unit

        override suspend fun notifyRequestSucceeded(tokenKey: String?) = Unit

        override suspend fun logout() = Unit
    }

    private object StubInstallSerializer : SystemInstallSerializer {
        override suspend fun awaitFreeAndMarkPending(
            packageName: String,
            timeoutMs: Long,
        ) = Unit

        override fun markCompleted(packageName: String) = Unit

        override fun onAppResumed() = Unit
    }

    private object StubApkInspector : ApkInspector {
        override suspend fun inspectFile(filePath: String): ApkInspection? = null

        override suspend fun inspectInstalled(packageName: String): ApkInspection? = null
    }

    private object StubTranslationRepository : TranslationRepository {
        override suspend fun translate(
            text: String,
            targetLanguage: String,
            sourceLanguage: String,
        ): TranslationResult = TranslationResult(text, "en")

        override fun getDeviceLanguageCode(): String = "en"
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

    private fun sampleInstalledApp(): InstalledApp =
        InstalledApp(
            packageName = "com.acme.app",
            repoId = 42L,
            repoName = "app",
            repoOwner = "acme",
            repoOwnerAvatarUrl = "https://example.invalid/a.png",
            repoDescription = "demo",
            primaryLanguage = "Kotlin",
            repoUrl = "https://github.com/acme/app",
            installedVersion = "v1.0.0",
            installedAssetName = "app-arm64.apk",
            installedAssetUrl = "https://github.com/acme/app/releases/download/v1.0.0/app-arm64.apk",
            latestVersion = "v1.0.0",
            latestAssetName = "app-arm64.apk",
            latestAssetUrl = "https://github.com/acme/app/releases/download/v1.0.0/app-arm64.apk",
            latestAssetSize = 4_096L,
            latestReleaseId = 101L,
            appName = "Acme App",
            installSource = InstallSource.MANUAL,
            installedAt = 1L,
            lastCheckedAt = 1L,
            lastUpdatedAt = 1L,
            isUpdateAvailable = false,
            signingFingerprint = "old-fp",
            systemArchitecture = "arm64-v8a",
            fileExtension = "apk",
            installedVersionCode = 90L,
        )

    private fun sampleRepo(): GithubRepoSummary =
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
            topics = null,
            releasesUrl = "https://api.github.com/repos/acme/app/releases",
            updatedAt = "2026-01-01T00:00:00Z",
        )

    private fun sampleRelease(): GithubRelease =
        GithubRelease(
            id = 101L,
            tagName = "v1.0.0",
            name = "v1.0.0",
            author = GithubUser(1L, "acme", "https://example.invalid/a.png", "https://github.com/acme"),
            tarballUrl = "https://example.invalid/tar",
            zipballUrl = "https://example.invalid/zip",
            publishedAt = "2026-01-01T00:00:00Z",
            assets =
                listOf(
                    GithubAsset(
                        id = 55L,
                        name = "app-arm64.apk",
                        contentType = "application/vnd.android.package-archive",
                        size = 4_096L,
                        downloadUrl = "https://github.com/acme/app/releases/download/v1.0.0/app-arm64.apk",
                        digest = null,
                    ),
                ),
            description = "release",
            htmlUrl = "https://github.com/acme/app/releases/tag/v1.0.0",
        )
}

private class RecordingExternalOrchestrator : DownloadOrchestrator {
    private val _downloads = MutableStateFlow<Map<String, OrchestratedDownload>>(emptyMap())
    override val downloads: StateFlow<Map<String, OrchestratedDownload>> = _downloads

    val enqueuedSignal = CompletableDeferred<DownloadSpec>()
    val cancelSignal = CompletableDeferred<String>()
    val deferredSignal = CompletableDeferred<String>()
    val cancelledPackages = CopyOnWriteArrayList<String>()
    val dismissedPackages = CopyOnWriteArrayList<String>()

    fun emitAwaitingInstall(
        packageName: String,
        filePath: String,
    ) {
        val current = _downloads.value[packageName] ?: return
        _downloads.value =
            _downloads.value + (
                packageName to
                    current.copy(
                        stage = DownloadStage.AwaitingInstall,
                        filePath = filePath,
                        progressPercent = 100,
                    )
            )
    }

    override fun observe(packageName: String): Flow<OrchestratedDownload?> = _downloads.map { it[packageName] }

    override suspend fun enqueue(spec: DownloadSpec): String {
        val entry =
            OrchestratedDownload(
                id = "id-${spec.packageName}",
                packageName = spec.packageName,
                repoOwner = spec.repoOwner,
                repoName = spec.repoName,
                displayAppName = spec.displayAppName,
                assetName = spec.asset.name,
                assetSize = spec.asset.size,
                downloadUrl = spec.asset.downloadUrl,
                releaseTag = spec.releaseTag,
                filePath = null,
                installPolicy = spec.installPolicy,
                stage = DownloadStage.Downloading,
                progressPercent = 25,
                bytesDownloaded = 1_024L,
                totalBytes = spec.asset.size,
            )
        _downloads.value = _downloads.value + (spec.packageName to entry)
        enqueuedSignal.complete(spec)
        return entry.id
    }

    override suspend fun downgradeToDeferred(packageName: String) {
        deferredSignal.complete(packageName)
    }

    override suspend fun cancel(packageName: String) {
        cancelledPackages.add(packageName)
        cancelSignal.complete(packageName)
    }

    override suspend fun resume(packageName: String) = Unit

    override suspend fun retry(packageName: String) = Unit

    override suspend fun discard(packageName: String) = Unit

    override suspend fun installPending(packageName: String): InstallOutcome? = null

    override fun dismiss(packageName: String) {
        dismissedPackages.add(packageName)
        _downloads.value = _downloads.value - packageName
    }
}

private fun <T : Any> proxyStub(clazz: Class<T>): T =
    clazz.cast(
        Proxy.newProxyInstance(clazz.classLoader, arrayOf<Class<*>>(clazz)) { proxy, method, args ->
            when (method.name) {
                "toString" -> "stub-${clazz.simpleName}"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> if (method.returnType == Flow::class.java) emptyFlow<Any>() else null
            }
        },
    )
