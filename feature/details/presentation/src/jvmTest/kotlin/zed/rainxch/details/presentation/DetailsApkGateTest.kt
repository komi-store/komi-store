package zed.rainxch.details.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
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
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.installation.ApkInstallDecision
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
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.WriteSubmissionRunner
import zed.rainxch.core.domain.system.ApkInspector
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.InstallFailureReason
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import zed.rainxch.details.domain.model.ApkValidationResult
import zed.rainxch.details.domain.model.CachedReleases
import zed.rainxch.details.domain.model.RepoStats
import zed.rainxch.details.domain.model.TranslationResult
import zed.rainxch.details.domain.repository.DetailsRepository
import zed.rainxch.details.domain.repository.LanguageCode
import zed.rainxch.details.domain.repository.ReadmeContent
import zed.rainxch.details.domain.repository.ReadmePath
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.domain.system.AttestationVerifier
import zed.rainxch.details.domain.system.InstallationManager
import zed.rainxch.details.presentation.model.LogResult
import java.lang.reflect.Proxy
import java.util.Queue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DetailsApkGateTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        appScope.cancel()
    }

    @Test
    fun monorepoSideBySideInstallAllowsSiblingPackageWhenNotUpdating() =
        runBlocking {
            val k9 = sampleInstalledApp(pkg = "com.fsck.k9", version = "K9_6_800", code = 100L, isUpdate = false)
            val thunderbirdApk = ApkPackageInfo("net.thunderbird.android", "24.0", 200L, "Thunderbird", null)
            val env =
                buildEnv(
                    installed = k9,
                    apkInfo = thunderbirdApk,
                    packageMismatchOnUpdate = false,
                    releaseTag = "THUNDERBIRD_24_0",
                )
            val collectJob = launch { env.vm.state.collect {} }
            try {
                withTimeout(5_000L) { env.vm.state.first { it.selectedRelease != null && it.installedApp != null } }
                env.vm.onAction(DetailsAction.InstallPrimary)
                val spec = withTimeout(5_000L) { env.enqueuedSpec.await() }
                withTimeout(5_000L) { env.installInvoked.await() }
                assertFalse(spec.enforceTargetPackage)
                assertEquals(1, env.installCalls.get())
            } finally {
                collectJob.cancel()
                env.store.clear()
            }
        }

    @Test
    fun updatePathEnforcesTargetPackageAndPostDownloadVersionCodeDowngradeWarns() =
        runBlocking {
            val existing = sampleInstalledApp(pkg = "com.acme.demo", version = "v1.0.0", code = 500L, isUpdate = true)
            val downgradeApk = ApkPackageInfo("com.acme.demo", "2.0.0", 400L, "Demo", null)
            val env = buildEnv(installed = existing, apkInfo = downgradeApk, packageMismatchOnUpdate = false)
            val collectJob = launch { env.vm.state.collect {} }
            try {
                withTimeout(5_000L) { env.vm.state.first { it.selectedRelease != null && it.installedApp != null } }
                env.vm.onAction(DetailsAction.UpdateApp)
                val spec = withTimeout(5_000L) { env.enqueuedSpec.await() }
                val warned = withTimeout(5_000L) { env.vm.state.first { it.downgradeWarning != null } }
                assertTrue(spec.enforceTargetPackage)
                assertEquals("2026-02-01T00:00:00Z", spec.releasePublishedAt)
                assertNotNull(warned.downgradeWarning)
                assertEquals(0, env.installCalls.get())

                env.downloads.update { state ->
                    state.mapValues { (_, entry) -> entry.copy(gateConflict = ApkInstallDecision.VersionCodeDowngrade(500L, 400L)) }
                }
                env.vm.onAction(DetailsAction.OnDismissDowngradeWarning)
                assertTrue("com.acme.demo" in env.dismissed, "a declined download must not fail later")
            } finally {
                collectJob.cancel()
                env.store.clear()
            }
        }

    @Test
    fun aFailureOfAHandedOffInstallReachesThePage() =
        runBlocking {
            val existing = sampleInstalledApp(pkg = "com.acme.demo", version = "v1.0.0", code = 100L, isUpdate = true)
            val env =
                buildEnv(
                    installed = existing,
                    apkInfo = ApkPackageInfo("com.acme.demo", "2.0.0", 200L, "Demo", null),
                    packageMismatchOnUpdate = false,
                    installOutcome = InstallOutcome.DELEGATED_TO_SYSTEM,
                )
            val collectJob = launch { env.vm.state.collect {} }
            try {
                withTimeout(5_000L) { env.vm.state.first { it.selectedRelease != null && it.installedApp != null } }
                env.vm.onAction(DetailsAction.UpdateApp)
                withTimeout(5_000L) { env.vm.state.first { st -> st.installLogs.any { it.result == LogResult.Updated } } }

                env.downloads.update { state ->
                    state.mapValues { (_, entry) ->
                        entry.copy(
                            stage = DownloadStage.Failed,
                            installFailureReason = InstallFailureReason.STORAGE,
                            errorMessage = "no space",
                        )
                    }
                }

                val failed =
                    withTimeout(5_000L) { env.vm.state.first { st -> st.installLogs.any { it.result is LogResult.Error } } }
                assertTrue(failed.installLogs.any { it.result == LogResult.Error("no space") })
            } finally {
                collectJob.cancel()
                env.store.clear()
            }
        }

    @Test
    fun aFailedDownloadNeverShowsTheInternalText() =
        runBlocking {
            val env =
                buildEnv(
                    installed = sampleInstalledApp(pkg = "com.acme.demo", version = "v1.0.0", code = 100L, isUpdate = true),
                    apkInfo = ApkPackageInfo("com.acme.demo", "2.0.0", 200L, "Demo", null),
                    packageMismatchOnUpdate = false,
                    enqueuedAs = {
                        it.copy(
                            stage = DownloadStage.Failed,
                            errorMessage = "offlineSuspended",
                            failureCode = FailureCode.NetworkUnreachable,
                        )
                    },
                )
            val collectJob = launch { env.vm.state.collect {} }
            try {
                withTimeout(5_000L) { env.vm.state.first { it.selectedRelease != null && it.installedApp != null } }
                env.vm.onAction(DetailsAction.UpdateApp)

                val failed =
                    withTimeout(5_000L) { env.vm.state.first { st -> st.installLogs.any { it.result is LogResult.Error } } }
                assertTrue(failed.installLogs.none { it.result == LogResult.Error("offlineSuspended") })
            } finally {
                collectJob.cancel()
                env.store.clear()
            }
        }

    @Suppress("LongParameterList")
    private class TestEnv(
        val vm: DetailsViewModel,
        val store: ViewModelStore,
        val enqueuedSpec: CompletableDeferred<DownloadSpec>,
        val installInvoked: CompletableDeferred<Unit>,
        val installCalls: AtomicInteger,
        val downloads: MutableStateFlow<Map<String, OrchestratedDownload>>,
        val dismissed: Queue<String>,
    )

    private fun buildEnv(
        installed: InstalledApp,
        apkInfo: ApkPackageInfo,
        packageMismatchOnUpdate: Boolean,
        releaseTag: String = "v2.0.0",
        installOutcome: InstallOutcome = InstallOutcome.COMPLETED,
        enqueuedAs: (OrchestratedDownload) -> OrchestratedDownload = { it },
    ): TestEnv {
        val enqueuedSpec = CompletableDeferred<DownloadSpec>()
        val installInvoked = CompletableDeferred<Unit>()
        val installCalls = AtomicInteger(0)
        val downloadFlow = MutableStateFlow<Map<String, OrchestratedDownload>>(emptyMap())
        val lastSpec = AtomicReference<DownloadSpec?>(null)
        val installedRepo =
            object : InstalledAppsRepository by proxyStub(InstalledAppsRepository::class.java) {
                override fun getAppsByRepoIdAsFlow(repoId: Long): Flow<List<InstalledApp>> = flowOf(listOf(installed))

                override suspend fun getAppsByRepoId(repoId: Long): List<InstalledApp> = listOf(installed)

                override suspend fun getAppByPackage(packageName: String): InstalledApp? =
                    installed.takeIf { it.packageName == packageName }
            }
        val installManager =
            object : InstallationManager by proxyStub(InstallationManager::class.java) {
                override suspend fun validateApk(
                    filePath: String,
                    isUpdate: Boolean,
                    trackedPackageName: String?,
                ): ApkValidationResult {
                    val expectedTracked = trackedPackageName?.takeIf { packageMismatchOnUpdate && isUpdate }
                    return if (expectedTracked != null && apkInfo.packageName != expectedTracked) {
                        ApkValidationResult.PackageMismatch(apkInfo.packageName, expectedTracked)
                    } else {
                        ApkValidationResult.Valid(apkInfo)
                    }
                }
            }
        val dismissed = ConcurrentLinkedQueue<String>()
        val orchestrator = stubOrchestrator(downloadFlow, enqueuedSpec, lastSpec, dismissed, enqueuedAs)
        val installer = stubInstaller(installCalls, installInvoked, installOutcome)
        val (vm, store) = createViewModel(installedRepo, installManager, orchestrator, installer, releaseTag)
        return TestEnv(vm, store, enqueuedSpec, installInvoked, installCalls, downloadFlow, dismissed)
    }

    private fun createViewModel(
        installedRepo: InstalledAppsRepository,
        installManager: InstallationManager,
        orchestrator: DownloadOrchestrator,
        installer: Installer,
        releaseTag: String,
    ): Pair<DetailsViewModel, ViewModelStore> {
        val tweaksRepo =
            object : TweaksRepository by proxyStub(TweaksRepository::class.java) {
                override fun getAutoTranslateEnabled(): Flow<Boolean> = flowOf(false)

                override fun getShowAllPlatforms(): Flow<Boolean> = flowOf(false)

                override fun getDetailAutoLoadSections(): Flow<Boolean> = flowOf(true)

                override fun getApkInspectCoachmarkShown(): Flow<Boolean> = flowOf(true)

                override fun getChannelChipCoachmarkShown(): Flow<Boolean> = flowOf(true)
            }
        val sessionRepo =
            object : UserSessionRepository by proxyStub(UserSessionRepository::class.java) {
                override fun isUserLoggedIn(): Flow<Boolean> = flowOf(true)

                override suspend fun isCurrentlyUserLoggedIn(): Boolean = true
            }
        val logger = silentLogger()
        val vm =
            DetailsViewModel(
                repositoryId = 100L,
                ownerParam = "acme",
                repoParam = "demo-app",
                sourceHostParam = null,
                detailsRepository = fakeDetailsRepo(releaseTag),
                installer = installer,
                platform = Platform.ANDROID,
                helper = proxyStub(BrowserHelper::class.java),
                shareManager = proxyStub(ShareManager::class.java),
                installedAppsRepository = installedRepo,
                favouritesRepository = proxyStub(FavouritesRepository::class.java),
                starredRepository = proxyStub(StarredRepository::class.java),
                packageMonitor = emptyPackageMonitor(),
                syncInstalledAppsUseCase = SyncInstalledAppsUseCase(emptyPackageMonitor(), installedRepo, Platform.ANDROID, logger),
                translationRepository = stubTranslationRepo(),
                logger = logger,
                isComingFromUpdate = false,
                tweaksRepository = tweaksRepo,
                seenReposRepository = proxyStub(SeenReposRepository::class.java),
                installationManager = installManager,
                attestationVerifier = proxyStub(AttestationVerifier::class.java),
                downloadOrchestrator = orchestrator,
                externalImportRepository = proxyStub(ExternalImportRepository::class.java),
                apkInspector = proxyStub(ApkInspector::class.java),
                systemInstallSerializer = emptySerializer(),
                userSessionRepository = sessionRepo,
                reviewsRepository =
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
                    },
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

    private fun fakeDetailsRepo(releaseTag: String): DetailsRepository =
        object : DetailsRepository by proxyStub(DetailsRepository::class.java) {
            override suspend fun getRepositoryById(id: Long): GithubRepoSummary = sampleRepo()

            override suspend fun getRepositoryByOwnerAndName(
                owner: String,
                name: String,
                sourceHost: String?,
            ): GithubRepoSummary = sampleRepo()

            override suspend fun refreshRepository(
                owner: String,
                name: String,
            ): GithubRepoSummary = sampleRepo()

            override suspend fun getAllReleases(
                owner: String,
                repo: String,
                defaultBranch: String,
                sourceHost: String?,
                bypassCache: Boolean,
                allowStale: Boolean,
                preferDirectSource: Boolean,
            ): List<GithubRelease> = listOf(sampleRelease(releaseTag))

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
            ): Triple<ReadmeContent, LanguageCode?, ReadmePath>? = Triple("# Demo", "en", "README.md")

            override suspend fun getRepoStats(
                owner: String,
                repo: String,
                sourceHost: String?,
            ): RepoStats = RepoStats(1, 0, 0)
        }

    private fun stubOrchestrator(
        flow: MutableStateFlow<Map<String, OrchestratedDownload>>,
        enqueuedSpec: CompletableDeferred<DownloadSpec>,
        lastSpec: AtomicReference<DownloadSpec?>,
        dismissed: Queue<String>,
        enqueuedAs: (OrchestratedDownload) -> OrchestratedDownload,
    ): DownloadOrchestrator =
        object : DownloadOrchestrator {
            override val downloads: StateFlow<Map<String, OrchestratedDownload>> = flow

            override fun observe(packageName: String): Flow<OrchestratedDownload?> = flowOf(flow.value[packageName])

            override suspend fun enqueue(spec: DownloadSpec): String {
                lastSpec.set(spec)
                enqueuedSpec.complete(spec)
                val ready =
                    OrchestratedDownload(
                        id = spec.packageName,
                        packageName = spec.packageName,
                        repoOwner = spec.repoOwner,
                        repoName = spec.repoName,
                        displayAppName = spec.displayAppName,
                        assetName = spec.asset.name,
                        assetSize = spec.asset.size,
                        assetId = spec.asset.id,
                        downloadUrl = spec.asset.downloadUrl,
                        releaseTag = spec.releaseTag,
                        releaseId = spec.releaseId,
                        filePath = "/tmp/demo.apk",
                        installPolicy = InstallPolicy.InstallWhileForeground,
                        stage = DownloadStage.AwaitingInstall,
                        progressPercent = 100,
                    )
                flow.value = mapOf(spec.packageName to enqueuedAs(ready))
                return spec.packageName
            }

            override suspend fun downgradeToDeferred(packageName: String) = Unit

            override suspend fun cancel(packageName: String) = Unit

            override suspend fun resume(packageName: String) = Unit

            override suspend fun retry(packageName: String) = Unit

            override suspend fun discard(packageName: String) = Unit

            override suspend fun installPending(packageName: String) = null

            override fun dismiss(packageName: String) {
                dismissed += packageName
            }
        }

    private fun stubInstaller(
        installCalls: AtomicInteger,
        installInvoked: CompletableDeferred<Unit>,
        installOutcome: InstallOutcome,
    ): Installer =
        Proxy.newProxyInstance(Installer::class.java.classLoader, arrayOf(Installer::class.java)) { _, method, args ->
            when (method.name) {
                "detectSystemArchitecture" -> {
                    SystemArchitecture.AARCH64
                }

                "isAssetInstallable", "isSupported" -> {
                    true
                }

                "choosePrimaryAsset" -> {
                    (args?.firstOrNull() as? List<*>)?.firstOrNull()
                }

                "isObtainiumInstalled", "isAppManagerInstalled" -> {
                    false
                }

                "ensurePermissionsOrThrow" -> {
                    Unit
                }

                "install" -> {
                    installCalls.incrementAndGet()
                    installInvoked.complete(Unit)
                    installOutcome
                }

                else -> {
                    null
                }
            }
        } as Installer

    private fun stubTranslationRepo(): TranslationRepository =
        object : TranslationRepository {
            override suspend fun translate(
                text: String,
                targetLanguage: String,
                sourceLanguage: String,
            ): TranslationResult = TranslationResult(text, "en")

            override fun getDeviceLanguageCode(): String = "en"
        }

    private fun emptyPackageMonitor(): PackageMonitor =
        object : PackageMonitor {
            override suspend fun isPackageInstalled(packageName: String): Boolean = true

            override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? = null

            override suspend fun getAllInstalledPackageNames(): Set<String> = emptySet()

            override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

            override fun canEnumerateInstalledPackages(): Boolean = true
        }

    private fun emptySerializer(): SystemInstallSerializer =
        object : SystemInstallSerializer {
            override suspend fun awaitFreeAndMarkPending(
                packageName: String,
                timeoutMs: Long,
            ) = Unit

            override fun markCompleted(packageName: String) = Unit

            override fun onAppResumed() = Unit
        }

    private fun silentLogger(): KomiStoreLogger =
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

    private fun sampleRepo(): GithubRepoSummary =
        GithubRepoSummary(
            id = 100L,
            name = "demo-app",
            fullName = "acme/demo-app",
            owner = GithubUser(id = 1L, login = "acme", avatarUrl = "", htmlUrl = ""),
            description = "Demo",
            defaultBranch = "main",
            htmlUrl = "https://github.com/acme/demo-app",
            stargazersCount = 1,
            forksCount = 0,
            language = "Kotlin",
            topics = emptyList(),
            releasesUrl = "",
            updatedAt = "2026-01-01T00:00:00Z",
        )

    private fun sampleRelease(tagName: String = "v2.0.0"): GithubRelease =
        GithubRelease(
            id = 20L,
            tagName = tagName,
            name = tagName,
            author = GithubUser(id = 1L, login = "acme", avatarUrl = "", htmlUrl = ""),
            publishedAt = "2026-02-01T00:00:00Z",
            description = "Notes",
            assets =
                listOf(
                    GithubAsset(
                        id = 200L,
                        name = "thunderbird-24.0.apk",
                        contentType = "application/vnd.android.package-archive",
                        size = 1024L,
                        downloadUrl = "https://example.com/thunderbird-24.0.apk",
                        uploader = GithubUser(id = 1L, login = "acme", avatarUrl = "", htmlUrl = ""),
                    ),
                ),
            tarballUrl = "",
            zipballUrl = "",
            htmlUrl = "https://github.com/acme/demo-app/releases/tag/$tagName",
        )

    private fun sampleInstalledApp(
        pkg: String,
        version: String,
        code: Long,
        isUpdate: Boolean,
    ): InstalledApp =
        InstalledApp(
            packageName = pkg,
            repoId = 100L,
            repoName = "demo-app",
            repoOwner = "acme",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = "Kotlin",
            repoUrl = "https://github.com/acme/demo-app",
            installedVersion = version,
            installedAssetName = null,
            installedAssetUrl = null,
            latestVersion = if (isUpdate) "v2.0.0" else null,
            latestAssetName = if (isUpdate) "thunderbird-24.0.apk" else null,
            latestAssetUrl = if (isUpdate) "https://example.com/thunderbird-24.0.apk" else null,
            latestAssetSize = 1024L,
            latestReleaseId = if (isUpdate) 20L else null,
            appName = "Demo",
            installSource = InstallSource.MANUAL,
            installedAt = 1L,
            lastCheckedAt = 1L,
            lastUpdatedAt = 1L,
            isUpdateAvailable = isUpdate,
            signingFingerprint = null,
            systemArchitecture = "arm64-v8a",
            fileExtension = "apk",
            installedVersionCode = code,
        )
}
