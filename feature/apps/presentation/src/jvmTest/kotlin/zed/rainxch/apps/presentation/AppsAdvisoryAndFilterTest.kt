package zed.rainxch.apps.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.apps.domain.repository.AppsRepository
import zed.rainxch.apps.presentation.mappers.toDomain
import zed.rainxch.apps.presentation.mappers.toUi
import zed.rainxch.apps.presentation.model.DeviceAppUi
import zed.rainxch.apps.presentation.model.InstalledAppUi
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.ReviewsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskHandle
import zed.rainxch.core.domain.scheduling.UpdateSummary
import zed.rainxch.core.domain.scheduling.UpdateTasks
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerKind
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.RepoMatchResult
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.update.UpdateAdvisory
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AppsAdvisoryAndFilterTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        appScope.cancel()
    }

    @Test
    fun showAndDismissAheadWarningUpdatesStateAndPreservesAdvisoryMapping() =
        runBlocking {
            val domainApp = sampleAppUi(advisory = UpdateAdvisory.LOCAL_AHEAD_OF_REMOTE).toDomain()
            val mappedUi = domainApp.toUi()
            assertEquals(UpdateAdvisory.LOCAL_AHEAD_OF_REMOTE, domainApp.advisory)
            assertEquals(UpdateAdvisory.LOCAL_AHEAD_OF_REMOTE, mappedUi.advisory)

            val vm = createAppsViewModel(installedRepo = proxyInstalledRepo())
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { vm.state.first { !it.isLoading } }

                vm.onAction(AppsAction.OnShowAheadWarning(mappedUi))
                val shown = withTimeout(5_000L) { vm.state.first { it.appAheadWarning != null } }
                assertEquals(mappedUi, shown.appAheadWarning)

                vm.onAction(AppsAction.OnDismissAheadWarning)
                val dismissed = withTimeout(5_000L) { vm.state.first { it.appAheadWarning == null } }
                assertNull(dismissed.appAheadWarning)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun saveAdvancedSettingsDelegatesRecheckToRepositoryWithoutDuplicateCheckForUpdates() =
        runBlocking {
            val filterSaved = CompletableDeferred<String?>()
            val setAssetFilterCalls = AtomicInteger(0)
            val directCheckCalls = AtomicInteger(0)
            val installedRepo =
                object : InstalledAppsRepository by proxyInstalledRepo() {
                    override suspend fun setAssetFilter(
                        packageName: String,
                        regex: String?,
                        fallbackToOlderReleases: Boolean,
                    ) {
                        setAssetFilterCalls.incrementAndGet()
                        filterSaved.complete(regex)
                    }

                    override suspend fun checkForUpdates(
                        packageName: String,
                        demand: TaskDemand?,
                        userInitiated: Boolean,
                    ): Boolean {
                        directCheckCalls.incrementAndGet()
                        return true
                    }
                }
            val app = sampleAppUi(advisory = null)
            val vm = createAppsViewModel(installedRepo = installedRepo)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { vm.state.first { !it.isLoading } }

                vm.onAction(AppsAction.OnOpenAdvancedSettings(app))
                vm.onAction(AppsAction.OnAdvancedFilterChanged(".*arm64.*"))
                vm.onAction(AppsAction.OnAdvancedSaveFilter)

                assertEquals(".*arm64.*", withTimeout(5_000L) { filterSaved.await() })
                withTimeout(5_000L) {
                    vm.state.first { it.advancedSettingsApp == null && !it.advancedSavingFilter }
                }
                delay(50L)
                assertEquals(1, setAssetFilterCalls.get())
                assertEquals(0, directCheckCalls.get())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun aSettingChangeWithoutAnAnswerIsMarkedUntilAnyLaterCheck() =
        runBlocking {
            val stored = sampleAppUi(advisory = null).toDomain()
            val apps = MutableStateFlow(listOf(stored))
            val installedRepo =
                object : InstalledAppsRepository by proxyInstalledRepo() {
                    override suspend fun setIncludePreReleases(
                        packageName: String,
                        enabled: Boolean,
                    ) {
                        apps.value = listOf(stored.copy(includePreReleases = enabled, lastCheckedAt = 0L))
                    }

                    override suspend fun checkForUpdates(
                        packageName: String,
                        demand: TaskDemand?,
                        userInitiated: Boolean,
                    ): Boolean = false
                }
            val vm = createAppsViewModel(installedRepo = installedRepo, apps = apps)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { vm.state.first { it.apps.isNotEmpty() } }

                vm.onAction(AppsAction.OnTogglePreReleases(stored.packageName, true))

                val pending = withTimeout(5_000L) { vm.state.first { it.recheckPendingPackages.isNotEmpty() } }
                assertEquals(setOf(stored.packageName), pending.recheckPendingPackages.toSet())

                apps.value = listOf(stored.copy(lastCheckedAt = Long.MAX_VALUE))

                val settled = withTimeout(5_000L) { vm.state.first { it.recheckPendingPackages.isEmpty() } }
                assertEquals(emptySet<String>(), settled.recheckPendingPackages.toSet())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun aSettingChangeWithoutAnAnswerIsStillMarkedAfterARestart() =
        runBlocking {
            val stored = sampleAppUi(advisory = null).toDomain().copy(lastCheckedAt = 0L)
            val vm = createAppsViewModel(installedRepo = proxyInstalledRepo(), apps = flowOf(listOf(stored)))
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                val shown = withTimeout(5_000L) { vm.state.first { it.apps.isNotEmpty() } }

                assertEquals(setOf(stored.packageName), shown.recheckPendingPackages.toSet())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun linkingByHandSearchesWithTheSigningKeyOfTheApp() =
        runBlocking {
            val scanned =
                ExternalAppCandidate(
                    packageName = "org.example.calculator",
                    appLabel = "Calculator",
                    versionName = "1.4.0",
                    versionCode = 14L,
                    signingFingerprint = "AA:BB",
                    installerKind = InstallerKind.SIDELOAD,
                    manifestHint = null,
                    firstSeenAt = 0L,
                )
            val searched = CompletableDeferred<List<ExternalAppCandidate>>()
            val externalImport =
                object : ExternalImportRepository by proxyStub(ExternalImportRepository::class.java) {
                    override fun pendingCandidateCountFlow(): Flow<Int> = flowOf(0)

                    override suspend fun candidateFor(packageName: String): ExternalAppCandidate? =
                        scanned.takeIf { it.packageName == packageName }

                    override suspend fun startMatchSession(candidates: List<ExternalAppCandidate>): List<RepoMatchResult> {
                        searched.complete(candidates)
                        return emptyList()
                    }
                }
            val vm = createAppsViewModel(installedRepo = proxyInstalledRepo(), externalImport = externalImport)
            val store = attachToStore(vm)
            try {
                val picked =
                    DeviceAppUi(
                        packageName = scanned.packageName,
                        appName = scanned.appLabel,
                        versionName = scanned.versionName,
                        versionCode = scanned.versionCode,
                        signingFingerprint = null,
                    )
                vm.onAction(AppsAction.OnDeviceAppSelected(picked))

                assertEquals(listOf(scanned), withTimeout(5_000L) { searched.await() })
            } finally {
                store.clear()
            }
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

    private fun proxyInstalledRepo(): InstalledAppsRepository =
        object : InstalledAppsRepository by proxyStub(InstalledAppsRepository::class.java) {
            override fun getAllInstalledApps(): Flow<List<InstalledApp>> = flowOf(emptyList())
        }

    private fun createAppsViewModel(
        installedRepo: InstalledAppsRepository,
        apps: Flow<List<InstalledApp>> = flowOf(emptyList()),
        externalImport: ExternalImportRepository? = null,
    ): AppsViewModel {
        val appsRepo =
            object : AppsRepository by proxyStub(AppsRepository::class.java) {
                override suspend fun getApps(): Flow<List<InstalledApp>> = apps
            }
        val tweaksRepo =
            object : TweaksRepository by proxyStub(TweaksRepository::class.java) {
                override fun getAppsSortRule(): Flow<String?> = flowOf(null)

                override fun getCustomForgeHosts(): Flow<Set<String>> = flowOf(emptySet())
            }
        val externalImportRepo =
            externalImport
                ?: object : ExternalImportRepository by proxyStub(ExternalImportRepository::class.java) {
                    override fun pendingCandidateCountFlow(): Flow<Int> = flowOf(0)
                }
        val reviewsRepo =
            object : ReviewsRepository by proxyStub(ReviewsRepository::class.java) {
                override suspend fun getSummaries(targets: List<zed.rainxch.core.domain.model.reviews.ReviewTarget>) =
                    Result.success(
                        emptyMap<zed.rainxch.core.domain.model.reviews.ReviewTarget, zed.rainxch.core.domain.model.reviews.RepoRating>(),
                    )
            }
        val logger = silentLogger()
        val packageMonitor = emptyPackageMonitor()
        return AppsViewModel(
            appsRepository = appsRepo,
            installer = proxyStub(Installer::class.java),
            downloader = proxyStub(Downloader::class.java),
            installedAppsRepository = installedRepo,
            updateTasks = emptyUpdateTasks(),
            syncInstalledAppsUseCase = SyncInstalledAppsUseCase(packageMonitor, installedRepo, Platform.ANDROID, logger),
            logger = logger,
            shareManager = proxyStub(ShareManager::class.java),
            tweaksRepository = tweaksRepo,
            downloadOrchestrator = emptyOrchestrator(),
            externalImportRepository = externalImportRepo,
            systemInstallSerializer = emptySerializer(),
            reviewsRepository = reviewsRepo,
            appScope = appScope,
        )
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

    private fun emptyPackageMonitor(): PackageMonitor =
        object : PackageMonitor {
            override suspend fun isPackageInstalled(packageName: String): Boolean = false

            override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? = null

            override suspend fun getAllInstalledPackageNames(): Set<String> = emptySet()

            override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

            override fun canEnumerateInstalledPackages(): Boolean = true
        }

    private fun emptyUpdateTasks(): UpdateTasks =
        object : UpdateTasks {
            override suspend fun checkWindow(
                packageName: String,
                demand: TaskDemand,
                userInitiated: Boolean,
            ): TaskHandle<zed.rainxch.core.domain.model.update.UpdateCheckResult> = throw UnsupportedOperationException()

            override suspend fun checkAll(
                demand: TaskDemand,
                userInitiated: Boolean,
            ): TaskHandle<UpdateSummary> = throw UnsupportedOperationException()

            override suspend fun cancelWindow(packageName: String) = Unit

            override suspend fun cancelAll() = Unit

            override suspend fun resetSoftState() = Unit
        }

    private fun emptyOrchestrator(): DownloadOrchestrator =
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

    private fun emptySerializer(): SystemInstallSerializer =
        object : SystemInstallSerializer {
            override suspend fun awaitFreeAndMarkPending(
                packageName: String,
                timeoutMs: Long,
            ) = Unit

            override fun markCompleted(packageName: String) = Unit

            override fun onAppResumed() = Unit
        }

    private fun sampleAppUi(advisory: UpdateAdvisory?): InstalledAppUi =
        InstalledAppUi(
            packageName = "com.acme.app",
            repoId = 1L,
            repoName = "app",
            repoOwner = "acme",
            repoOwnerAvatarUrl = "https://example.invalid/a.png",
            repoDescription = null,
            primaryLanguage = "Kotlin",
            repoUrl = "https://github.com/acme/app",
            installedVersion = "2.0.0",
            installedAssetName = "app.apk",
            installedAssetUrl = "https://example.invalid/app.apk",
            latestVersion = "1.0.0",
            latestAssetName = "app.apk",
            latestAssetUrl = "https://example.invalid/app.apk",
            latestAssetSize = 1024L,
            appName = "Acme App",
            installSource = InstallSource.THIS_APP,
            installedAt = 1L,
            lastCheckedAt = 1L,
            lastUpdatedAt = 1L,
            isUpdateAvailable = false,
            signingFingerprint = null,
            systemArchitecture = "arm64-v8a",
            fileExtension = "apk",
            advisory = advisory,
        )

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
