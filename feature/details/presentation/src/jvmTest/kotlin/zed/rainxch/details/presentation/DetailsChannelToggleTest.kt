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
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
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
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.WriteSubmissionRunner
import zed.rainxch.core.domain.system.ApkInspector
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import zed.rainxch.details.domain.model.CachedReleases
import zed.rainxch.details.domain.model.ReleaseCategory
import zed.rainxch.details.domain.model.RepoStats
import zed.rainxch.details.domain.model.TranslationResult
import zed.rainxch.details.domain.repository.DetailsRepository
import zed.rainxch.details.domain.repository.LanguageCode
import zed.rainxch.details.domain.repository.ReadmeContent
import zed.rainxch.details.domain.repository.ReadmePath
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.domain.system.AttestationVerifier
import zed.rainxch.details.domain.system.InstallationManager
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DetailsChannelToggleTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        appScope.cancel()
    }

    @Test
    fun toggleIncludeBetasReusesInMemoryReleasesAndOverridesManualPickToPreRelease() =
        runBlocking {
            val stable = sampleRelease(id = 10L, tag = "v1.0.0", isPrerelease = false, publishedAt = "2026-01-01T00:00:00Z")
            val beta = sampleRelease(id = 20L, tag = "v2.0.0-beta.1", isPrerelease = true, publishedAt = "2026-02-01T00:00:00Z")
            val initial = sampleInstalledApp(version = "v1.0.0", includePreReleases = false)
            val env =
                buildEnv(releases = listOf(beta, stable), initialApp = initial, autoLoadSections = true) { app, enabled ->
                    if (enabled) {
                        app.copy(
                            includePreReleases = true,
                            isUpdateAvailable = true,
                            latestReleaseId = beta.id,
                            latestVersion = beta.tagName,
                            latestAssetName = beta.assets.first().name,
                        )
                    } else {
                        app.copy(includePreReleases = false, isUpdateAvailable = false)
                    }
                }
            val collectJob = launch { env.vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    env.vm.state.first { it.allReleases.size == 2 && it.installedApp != null }
                }
                env.vm.onAction(DetailsAction.SelectRelease(stable))
                withTimeout(5_000L) { env.vm.state.first { it.selectedRelease?.id == stable.id } }
                val fetchesBeforeToggle = env.probes.detailsAllReleasesCalls.get()

                env.vm.onAction(DetailsAction.ToggleIncludeBetas)
                val updated =
                    withTimeout(5_000L) {
                        env.vm.state.first {
                            it.selectedRelease?.id == beta.id &&
                                it.installedApp?.includePreReleases == true
                        }
                    }
                assertEquals(fetchesBeforeToggle, env.probes.detailsAllReleasesCalls.get())
                assertEquals(1, env.probes.withReleasesCalls.get())
                assertEquals(0, env.probes.directCheckCalls.get())
                assertEquals(ReleaseCategory.PRE_RELEASE, updated.selectedReleaseCategory)
                assertEquals("demo-v2.0.0-beta.1-arm64.apk", updated.primaryAsset?.name)
            } finally {
                collectJob.cancel()
                env.store.clear()
            }
        }

    @Test
    fun toggleIncludeBetasOffSwitchesBackToStableAndHighlightsCanSwitchToStableWhenOutOfWindow() =
        runBlocking {
            val stable = sampleRelease(id = 10L, tag = "v1.0.0", isPrerelease = false, publishedAt = "2026-01-01T00:00:00Z")
            val beta = sampleRelease(id = 20L, tag = "v2.0.0-beta.1", isPrerelease = true, publishedAt = "2026-02-01T00:00:00Z")
            val initial = sampleInstalledApp(version = "v3.0.0-beta.1", includePreReleases = true)
            val env =
                buildEnv(releases = listOf(beta, stable), initialApp = initial, autoLoadSections = true) { app, enabled ->
                    app.copy(includePreReleases = enabled, isUpdateAvailable = false, latestReleaseId = null)
                }
            val collectJob = launch { env.vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    env.vm.state.first { it.allReleases.size == 2 && it.installedApp != null }
                }
                env.vm.onAction(DetailsAction.SelectRelease(beta))
                withTimeout(5_000L) { env.vm.state.first { it.selectedRelease?.id == beta.id } }

                env.vm.onAction(DetailsAction.ToggleIncludeBetas)
                val updated =
                    withTimeout(5_000L) {
                        env.vm.state.first {
                            it.selectedRelease?.id == stable.id &&
                                it.installedApp?.includePreReleases == false
                        }
                    }
                assertEquals(1, env.probes.withReleasesCalls.get())
                assertEquals(0, env.probes.directCheckCalls.get())
                assertEquals(ReleaseCategory.STABLE, updated.selectedReleaseCategory)
                assertTrue(updated.canSwitchToStable)
            } finally {
                collectJob.cancel()
                env.store.clear()
            }
        }

    @Test
    fun toggleIncludeBetasFallsBackToCheckForUpdatesWhenReleasesNotLoaded() =
        runBlocking {
            val initial = sampleInstalledApp(version = "v1.0.0", includePreReleases = false)
            val env =
                buildEnv(emptyList(), initialApp = initial, autoLoadSections = false, listReadAt = null) { app, enabled ->
                    app.copy(includePreReleases = enabled)
                }
            val collectJob = launch { env.vm.state.collect {} }
            try {
                withTimeout(5_000L) { env.vm.state.first { it.installedApp != null && !it.isLoading } }
                env.vm.onAction(DetailsAction.ToggleIncludeBetas)
                val demand = withTimeout(5_000L) { env.probes.fallbackCheckDemand.await() }
                assertEquals(TaskDemand.ForegroundNeeded, demand)
                assertEquals(true, env.probes.fallbackUserInitiated.get())
                assertEquals(0, env.probes.withReleasesCalls.get())
                assertEquals(1, env.probes.directCheckCalls.get())
            } finally {
                collectJob.cancel()
                env.store.clear()
            }
        }

    @Test
    fun toggleIncludeBetasDoesNotJudgeTheUpdateWithAnOldList() =
        runBlocking {
            val stable = sampleRelease(id = 10L, tag = "v1.0.0", isPrerelease = false, publishedAt = "2026-01-01T00:00:00Z")
            val beta = sampleRelease(id = 20L, tag = "v2.0.0-beta.1", isPrerelease = true, publishedAt = "2026-02-01T00:00:00Z")
            val initial = sampleInstalledApp(version = "v1.0.0", includePreReleases = false)
            val env =
                buildEnv(listOf(beta, stable), initialApp = initial, autoLoadSections = true, listReadAt = 0L) { app, _ -> app }
            val collectJob = launch { env.vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    env.vm.state.first { it.allReleases.size == 2 && it.installedApp != null }
                }
                env.vm.onAction(DetailsAction.ToggleIncludeBetas)

                withTimeout(5_000L) { env.probes.fallbackCheckDemand.await() }
                val shown = withTimeout(5_000L) { env.vm.state.first { it.selectedRelease?.id == beta.id } }
                assertEquals(true, shown.installedApp?.includePreReleases)
                assertEquals(0, env.probes.withReleasesCalls.get())
                assertEquals(1, env.probes.directCheckCalls.get())
            } finally {
                collectJob.cancel()
                env.store.clear()
            }
        }

    private class ToggleProbes {
        val detailsAllReleasesCalls = AtomicInteger(0)
        val withReleasesCalls = AtomicInteger(0)
        val directCheckCalls = AtomicInteger(0)
        val fallbackCheckDemand = CompletableDeferred<TaskDemand?>()
        val fallbackUserInitiated = AtomicReference<Boolean?>(null)
    }

    private class TestEnv(
        val vm: DetailsViewModel,
        val store: ViewModelStore,
        val probes: ToggleProbes,
    )

    private fun buildEnv(
        releases: List<GithubRelease>,
        initialApp: InstalledApp,
        autoLoadSections: Boolean,
        listReadAt: Long? = System.currentTimeMillis(),
        onToggleCheck: (InstalledApp, Boolean) -> InstalledApp,
    ): TestEnv {
        val probes = ToggleProbes()
        val appFlow = MutableStateFlow(listOf(initialApp))

        val detailsRepo = fakeDetailsRepo(releases, listReadAt, probes.detailsAllReleasesCalls)
        val installedRepo =
            object : InstalledAppsRepository by proxyStub(InstalledAppsRepository::class.java) {
                override fun getAppsByRepoIdAsFlow(repoId: Long): Flow<List<InstalledApp>> = appFlow

                override suspend fun getAppsByRepoId(repoId: Long): List<InstalledApp> = appFlow.value

                override suspend fun getAppByPackage(packageName: String): InstalledApp? =
                    appFlow.value.firstOrNull { it.packageName == packageName }

                override suspend fun setIncludePreReleases(
                    packageName: String,
                    enabled: Boolean,
                ) {
                    appFlow.value =
                        appFlow.value.map {
                            if (it.packageName == packageName) it.copy(includePreReleases = enabled, lastCheckedAt = 0L) else it
                        }
                }

                override suspend fun checkForUpdatesWithReleases(
                    packageName: String,
                    releases: List<GithubRelease>,
                ): Boolean {
                    probes.withReleasesCalls.incrementAndGet()
                    appFlow.value =
                        appFlow.value.map {
                            if (it.packageName == packageName) {
                                onToggleCheck(it, it.includePreReleases).copy(lastCheckedAt = 2L)
                            } else {
                                it
                            }
                        }
                    return true
                }

                override suspend fun checkForUpdates(
                    packageName: String,
                    demand: TaskDemand?,
                    userInitiated: Boolean,
                ): Boolean {
                    probes.directCheckCalls.incrementAndGet()
                    probes.fallbackUserInitiated.set(userInitiated)
                    probes.fallbackCheckDemand.complete(demand)
                    return true
                }
            }
        val (vm, store) = createViewModel(detailsRepo, installedRepo, autoLoadSections)
        return TestEnv(vm, store, probes)
    }

    private fun fakeDetailsRepo(
        releases: List<GithubRelease>,
        listReadAt: Long?,
        allReleasesCalls: AtomicInteger,
    ): DetailsRepository =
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
            ): List<GithubRelease> {
                allReleasesCalls.incrementAndGet()
                return releases
            }

            override suspend fun getCachedReleases(
                owner: String,
                repo: String,
                sourceHost: String?,
            ): CachedReleases? = listReadAt?.let { CachedReleases(releases, it) }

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
            ): RepoStats = RepoStats(stars = 1, forks = 0, openIssues = 0)
        }

    private fun createViewModel(
        detailsRepo: DetailsRepository,
        installedRepo: InstalledAppsRepository,
        autoLoadSections: Boolean,
    ): Pair<DetailsViewModel, ViewModelStore> {
        val tweaksRepo =
            object : TweaksRepository by proxyStub(TweaksRepository::class.java) {
                override fun getAutoTranslateEnabled(): Flow<Boolean> = flowOf(false)

                override fun getShowAllPlatforms(): Flow<Boolean> = flowOf(false)

                override fun getDetailAutoLoadSections(): Flow<Boolean> = flowOf(autoLoadSections)

                override fun getApkInspectCoachmarkShown(): Flow<Boolean> = flowOf(true)

                override fun getChannelChipCoachmarkShown(): Flow<Boolean> = flowOf(true)
            }
        val sessionRepo =
            object : UserSessionRepository by proxyStub(UserSessionRepository::class.java) {
                override fun isUserLoggedIn(): Flow<Boolean> = flowOf(true)

                override suspend fun isCurrentlyUserLoggedIn(): Boolean = true
            }
        val logger = silentLogger()
        val syncUseCase = SyncInstalledAppsUseCase(emptyPackageMonitor(), installedRepo, Platform.ANDROID, logger)
        val vm =
            DetailsViewModel(
                repositoryId = 100L,
                ownerParam = "acme",
                repoParam = "demo-app",
                sourceHostParam = null,
                detailsRepository = detailsRepo,
                installer = stubInstaller(),
                platform = Platform.ANDROID,
                helper = proxyStub(BrowserHelper::class.java),
                shareManager = proxyStub(ShareManager::class.java),
                installedAppsRepository = installedRepo,
                favouritesRepository = proxyStub(FavouritesRepository::class.java),
                starredRepository = proxyStub(StarredRepository::class.java),
                packageMonitor = emptyPackageMonitor(),
                syncInstalledAppsUseCase = syncUseCase,
                translationRepository = stubTranslationRepo(),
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

    private fun stubInstaller(): Installer =
        Proxy.newProxyInstance(Installer::class.java.classLoader, arrayOf(Installer::class.java)) { _, method, args ->
            when (method.name) {
                "detectSystemArchitecture" -> SystemArchitecture.AARCH64
                "isAssetInstallable" -> true
                "choosePrimaryAsset" -> (args?.firstOrNull() as? List<*>)?.firstOrNull()
                "isObtainiumInstalled", "isAppManagerInstalled" -> false
                else -> null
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

            override suspend fun getAllInstalledPackageNames(): Set<String> = setOf("com.acme.demo")

            override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

            override fun canEnumerateInstalledPackages(): Boolean = true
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

    private fun sampleRelease(
        id: Long,
        tag: String,
        isPrerelease: Boolean,
        publishedAt: String,
    ): GithubRelease {
        val assetName = "demo-$tag-arm64.apk"
        return GithubRelease(
            id = id,
            tagName = tag,
            name = "Release $tag",
            author = GithubUser(id = 1L, login = "acme", avatarUrl = "", htmlUrl = ""),
            publishedAt = publishedAt,
            description = "Notes for $tag",
            isPrerelease = isPrerelease,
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
    }

    private fun sampleInstalledApp(
        version: String,
        includePreReleases: Boolean,
    ): InstalledApp =
        InstalledApp(
            packageName = "com.acme.demo",
            repoId = 100L,
            repoName = "demo-app",
            repoOwner = "acme",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = "Kotlin",
            repoUrl = "https://github.com/acme/demo-app",
            installedVersion = version,
            installedAssetName = "demo-$version-arm64.apk",
            installedAssetUrl = "https://example.com/demo-$version-arm64.apk",
            latestVersion = "v1.0.0",
            latestAssetName = "demo-v1.0.0-arm64.apk",
            latestAssetUrl = "https://example.com/demo-v1.0.0-arm64.apk",
            latestAssetSize = 1_024L,
            appName = "Demo App",
            installSource = InstallSource.THIS_APP,
            installedAt = 1L,
            lastCheckedAt = 1L,
            lastUpdatedAt = 1L,
            isUpdateAvailable = false,
            signingFingerprint = null,
            systemArchitecture = "arm64-v8a",
            fileExtension = "apk",
            includePreReleases = includePreReleases,
        )
}
