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
import zed.rainxch.apps.domain.repository.AppsRepository
import zed.rainxch.apps.presentation.mappers.toUi
import zed.rainxch.apps.presentation.model.InstalledAppUi
import zed.rainxch.apps.presentation.model.UpdateState
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.reviews.RepoRating
import zed.rainxch.core.domain.model.reviews.ReviewTarget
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
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.InstallFailureReason
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.update.UpdateAdvisory
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import zed.rainxch.core.domain.utils.ResolvedRelease
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppsInstallGateAndUpdateFlagTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pendingStatusWrites = CopyOnWriteArrayList<Boolean>()

    @AfterTest
    fun tearDown() {
        appScope.cancel()
    }

    @Test
    fun hasActualUpdateRespectsUpdateCheckEnabledAndPendingInstall() {
        val base = sampleDomainApp()
        assertTrue(base.toUi().hasActualUpdate)
        assertFalse(base.copy(updateCheckEnabled = false).toUi().hasActualUpdate)
        assertFalse(base.copy(isPendingInstall = true).toUi().hasActualUpdate)
    }

    @Test
    fun aNewerReleaseIsOfferedInsteadOfTheWaitingFile() {
        val waiting =
            sampleDomainApp().copy(
                latestVersion = "v3.14.0",
                isPendingInstall = true,
                pendingInstallFilePath = "/tmp/app.apk",
                pendingInstallVersion = "v3.14.0",
            )
        assertFalse(waiting.toUi().hasActualUpdate)
        assertTrue(waiting.toUi().isReadyToInstall)

        val newerOnOffer = waiting.copy(latestVersion = "v3.15.0").toUi()
        assertTrue(newerOnOffer.hasActualUpdate)
        assertFalse(newerOnOffer.isReadyToInstall)
    }

    @Test
    fun libraryUpdateBlocksPackageMismatchWithoutDirtyingStoredRow() =
        runBlocking {
            val tempApk = File.createTempFile("komi-mismatched-", ".apk")
            val stored =
                sampleDomainApp().copy(
                    isPendingInstall = true,
                    pendingInstallFilePath = tempApk.absolutePath,
                    pendingInstallVersion = "v3.14.0",
                )
            val updatedRow = AtomicReference<InstalledApp?>(null)
            val foreignApk =
                ApkPackageInfo(
                    packageName = "dev.bikram.filepipe.gh",
                    versionName = "3.14.0",
                    versionCode = 314L,
                    appName = "FilePipe",
                    signingFingerprint = "AA:BB",
                )
            val env = buildEnv(stored, tempApk.absolutePath, foreignApk) { updatedRow.set(it) }
            val collectJob = launch { env.vm.state.collect {} }
            try {
                withTimeout(5_000L) { env.vm.state.first { !it.isLoading } }
                env.vm.onAction(AppsAction.OnUpdateApp(stored.copy(isPendingInstall = false).toUi()))
                withTimeout(5_000L) { env.rowUpdated.await() }
                assertEquals(true, env.lastSpec.get()?.enforceTargetPackage)
                assertEquals(0, env.installCalls.get())
                val persisted = updatedRow.get()
                assertEquals("2.21.0", persisted?.installedVersion)
                assertEquals(false, persisted?.isPendingInstall)
                assertNull(persisted?.pendingInstallFilePath)
                assertFalse(tempApk.exists())
            } finally {
                tempApk.delete()
                collectJob.cancel()
                env.store.clear()
            }
        }

    @Test
    fun libraryUpdateBlocksPhysicalVersionCodeDowngradeAndMarksAdvisory() =
        runBlocking {
            val tempApk = File.createTempFile("komi-downgrade-", ".apk")
            val stored = sampleDomainApp().copy(installedVersionCode = 500L)
            val updatedRow = AtomicReference<InstalledApp?>(null)
            val olderApk =
                ApkPackageInfo(
                    packageName = stored.packageName,
                    versionName = "3.14.0",
                    versionCode = 400L,
                    appName = "ObtainX",
                    signingFingerprint = null,
                )
            val env = buildEnv(stored, tempApk.absolutePath, olderApk) { updatedRow.set(it) }
            val collectJob = launch { env.vm.state.collect {} }
            try {
                withTimeout(5_000L) { env.vm.state.first { !it.isLoading } }
                env.vm.onAction(AppsAction.OnUpdateApp(stored.toUi()))
                withTimeout(5_000L) { env.rowUpdated.await() }
                assertEquals(0, env.installCalls.get())
                val persisted = updatedRow.get()
                assertEquals(false, persisted?.isUpdateAvailable)
                assertEquals(UpdateAdvisory.DOWNGRADE_REQUIRED, persisted?.advisory)
                assertFalse(tempApk.exists())
            } finally {
                tempApk.delete()
                collectJob.cancel()
                env.store.clear()
            }
        }

    @Test
    fun cancellingUpdateAllKeepsTheWaitingFileOfAFailedInstall() =
        runBlocking {
            val waiting =
                sampleDomainApp().copy(
                    isPendingInstall = true,
                    pendingInstallFilePath = "/tmp/app.apk",
                    pendingInstallVersion = "v3.14.0",
                )
            val updating = sampleDomainApp().copy(packageName = "dev.bikram.other", repoId = 2L)
            val env = buildEnv(waiting, "/tmp/app.apk", apkOf(waiting, 400L), listed = listOf(waiting, updating)) {}
            val collectJob = launch { env.vm.state.collect {} }
            try {
                env.downloads.value =
                    mapOf(
                        waiting.packageName to
                            download(waiting, DownloadStage.Failed).copy(installFailureReason = InstallFailureReason.STORAGE),
                        updating.packageName to download(updating, DownloadStage.Downloading),
                    )
                withTimeout(5_000L) {
                    env.vm.state.first { state ->
                        state.apps.any { it.updateState is UpdateState.Error } &&
                            state.apps.any { it.updateState is UpdateState.Downloading }
                    }
                }

                env.vm.onAction(AppsAction.OnCancelUpdateAll)

                val left = withTimeout(5_000L) { env.downloads.first { updating.packageName !in it } }
                assertEquals(setOf(waiting.packageName), left.keys)
            } finally {
                collectJob.cancel()
                env.store.clear()
            }
        }

    @Test
    fun anUpdateThatFailsBeforeItsDownloadLeavesTheOlderWaitingFileAlone() =
        runBlocking {
            val waiting =
                sampleDomainApp().copy(
                    latestAssetId = null,
                    isPendingInstall = true,
                    pendingInstallFilePath = "/tmp/app.apk",
                    pendingInstallVersion = "v3.13.0",
                )
            assertTrue(waiting.toUi().hasActualUpdate)
            val rateLimit = RateLimitException(RateLimitInfo(limit = 60, remaining = 0, resetTimestamp = 0))
            listOf(rateLimit, IllegalStateException("connection lost")).forEach { failure ->
                val env = buildEnv(waiting, "/tmp/app.apk", apkOf(waiting, 400L), lookupFailure = failure) {}
                try {
                    env.vm.onAction(AppsAction.OnUpdateApp(waiting.toUi()))
                    val message = withTimeout(5_000L) { env.vm.events.first() }
                    assertTrue(message is AppsEvent.ShowError)
                } finally {
                    env.store.clear()
                }
            }
            assertTrue(pendingStatusWrites.isEmpty())
        }

    @Test
    fun aRefusedOlderFileIsExplainedAndItsErrorGoesAwayWithTheFile() =
        runBlocking {
            val waitingFile = File.createTempFile("komi-older-", ".apk")
            val waiting =
                sampleDomainApp().copy(
                    installedVersionCode = 500L,
                    isPendingInstall = true,
                    pendingInstallFilePath = waitingFile.absolutePath,
                    pendingInstallVersion = "v3.14.0",
                )
            val env = buildEnv(waiting, waitingFile.absolutePath, apkOf(waiting, 400L), listed = listOf(waiting)) {}
            val collectJob = launch { env.vm.state.collect {} }
            try {
                withTimeout(5_000L) { env.vm.state.first { it.apps.isNotEmpty() } }

                env.vm.onAction(AppsAction.OnInstallPendingApp(waiting.toUi()))
                val message = withTimeout(5_000L) { env.vm.events.first() }
                assertTrue(message is AppsEvent.ShowError)
                assertTrue(waitingFile.exists())
                withTimeout(5_000L) { env.vm.state.first { it.apps.single().updateState is UpdateState.Error } }

                env.vm.onAction(AppsAction.OnConfirmDiscardPendingInstall(waiting.toUi()))
                val settled = withTimeout(5_000L) { env.vm.state.first { it.apps.single().updateState == UpdateState.Idle } }
                assertNull(settled.apps.single().error)
            } finally {
                waitingFile.delete()
                collectJob.cancel()
                env.store.clear()
            }
        }

    private fun apkOf(
        app: InstalledApp,
        versionCode: Long,
    ) = ApkPackageInfo(
        packageName = app.packageName,
        versionName = "3.14.0",
        versionCode = versionCode,
        appName = app.appName,
        signingFingerprint = null,
    )

    private fun download(
        app: InstalledApp,
        stage: DownloadStage,
    ) = OrchestratedDownload(
        id = app.packageName,
        packageName = app.packageName,
        repoOwner = app.repoOwner,
        repoName = app.repoName,
        displayAppName = app.appName,
        assetName = "app.apk",
        assetSize = 1024L,
        downloadUrl = "https://dl/app.apk",
        releaseTag = "v3.14.0",
        filePath = null,
        installPolicy = InstallPolicy.InstallWhileForeground,
        stage = stage,
        progressPercent = null,
    )

    private class TestEnv(
        val vm: AppsViewModel,
        val store: ViewModelStore,
        val installCalls: AtomicInteger,
        val lastSpec: AtomicReference<DownloadSpec?>,
        val rowUpdated: CompletableDeferred<Unit>,
        val downloads: MutableStateFlow<Map<String, OrchestratedDownload>>,
    )

    private fun buildEnv(
        initial: InstalledApp,
        filePath: String,
        apkInfo: ApkPackageInfo,
        listed: List<InstalledApp> = emptyList(),
        lookupFailure: Exception? = null,
        onUpdateRow: (InstalledApp) -> Unit,
    ): TestEnv {
        val installCalls = AtomicInteger(0)
        val lastSpec = AtomicReference<DownloadSpec?>(null)
        val rowUpdated = CompletableDeferred<Unit>()
        val downloadFlow = MutableStateFlow<Map<String, OrchestratedDownload>>(emptyMap())
        val installedRepo =
            object : InstalledAppsRepository by proxyStub(InstalledAppsRepository::class.java) {
                override fun getAllInstalledApps(): Flow<List<InstalledApp>> = flowOf(emptyList())

                override suspend fun getAppByPackage(packageName: String): InstalledApp? = initial.takeIf { it.packageName == packageName }

                override suspend fun updateApp(app: InstalledApp) {
                    onUpdateRow(app)
                    rowUpdated.complete(Unit)
                }

                override suspend fun resolveTrackedRelease(packageName: String): ResolvedRelease? = lookupFailure?.let { throw it }

                override suspend fun updatePendingStatus(
                    packageName: String,
                    isPending: Boolean,
                ) {
                    pendingStatusWrites += isPending
                }
            }
        val appsRepo =
            object : AppsRepository by proxyStub(AppsRepository::class.java) {
                override suspend fun getApps(): Flow<List<InstalledApp>> = flowOf(listed)
            }
        val installer = stubInstaller(apkInfo, installCalls)
        val orchestrator = stubOrchestrator(downloadFlow, filePath, lastSpec)
        val vm = createViewModel(appsRepo, installedRepo, installer, orchestrator)
        return TestEnv(vm, attachToStore(vm), installCalls, lastSpec, rowUpdated, downloadFlow)
    }

    private fun createViewModel(
        appsRepo: AppsRepository,
        installedRepo: InstalledAppsRepository,
        installer: Installer,
        orchestrator: DownloadOrchestrator,
    ): AppsViewModel {
        val tweaksRepo =
            object : TweaksRepository by proxyStub(TweaksRepository::class.java) {
                override fun getAppsSortRule(): Flow<String?> = flowOf(null)

                override fun getCustomForgeHosts(): Flow<Set<String>> = flowOf(emptySet())
            }
        val externalImportRepo =
            object : ExternalImportRepository by proxyStub(ExternalImportRepository::class.java) {
                override fun pendingCandidateCountFlow(): Flow<Int> = flowOf(0)
            }
        val reviewsRepo =
            object : ReviewsRepository by proxyStub(ReviewsRepository::class.java) {
                override suspend fun getSummaries(targets: List<ReviewTarget>) = Result.success(emptyMap<ReviewTarget, RepoRating>())
            }
        val logger = silentLogger()
        return AppsViewModel(
            appsRepository = appsRepo,
            installer = installer,
            downloader = proxyStub(Downloader::class.java),
            installedAppsRepository = installedRepo,
            updateTasks = emptyUpdateTasks(),
            syncInstalledAppsUseCase = SyncInstalledAppsUseCase(emptyPackageMonitor(), installedRepo, Platform.ANDROID, logger),
            logger = logger,
            shareManager = proxyStub(ShareManager::class.java),
            tweaksRepository = tweaksRepo,
            downloadOrchestrator = orchestrator,
            externalImportRepository = externalImportRepo,
            systemInstallSerializer = emptySerializer(),
            reviewsRepository = reviewsRepo,
            appScope = appScope,
        )
    }

    private fun stubInstaller(
        apkInfo: ApkPackageInfo,
        installCalls: AtomicInteger,
    ): Installer {
        val extractor =
            object : InstallerInfoExtractor {
                override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo = apkInfo
            }
        return Proxy.newProxyInstance(Installer::class.java.classLoader, arrayOf(Installer::class.java)) { _, method, _ ->
            when (method.name) {
                "isAssetInstallable" -> {
                    true
                }

                "ensurePermissionsOrThrow" -> {
                    Unit
                }

                "getApkInfoExtractor" -> {
                    extractor
                }

                "install" -> {
                    installCalls.incrementAndGet()
                    zed.rainxch.core.domain.system.InstallOutcome.COMPLETED
                }

                else -> {
                    null
                }
            }
        } as Installer
    }

    private fun stubOrchestrator(
        flow: MutableStateFlow<Map<String, OrchestratedDownload>>,
        filePath: String,
        lastSpec: AtomicReference<DownloadSpec?>,
    ): DownloadOrchestrator =
        object : DownloadOrchestrator {
            override val downloads: StateFlow<Map<String, OrchestratedDownload>> = flow

            override fun observe(packageName: String): Flow<OrchestratedDownload?> = flowOf(flow.value[packageName])

            override suspend fun enqueue(spec: DownloadSpec): String {
                lastSpec.set(spec)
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
                        filePath = filePath,
                        installPolicy = InstallPolicy.InstallWhileForeground,
                        stage = DownloadStage.AwaitingInstall,
                        progressPercent = 100,
                    )
                flow.value = mapOf(spec.packageName to ready)
                return spec.packageName
            }

            override suspend fun downgradeToDeferred(packageName: String) = Unit

            override suspend fun cancel(packageName: String) = Unit

            override suspend fun resume(packageName: String) = Unit

            override suspend fun retry(packageName: String) = Unit

            override suspend fun discard(packageName: String) = flow.update { it - packageName }

            override suspend fun installPending(packageName: String) = null

            override fun dismiss(packageName: String) {
                flow.value = flow.value - packageName
            }
        }

    private fun sampleDomainApp(): InstalledApp =
        InstalledApp(
            packageName = "dev.bikram.obtainx",
            repoId = 1L,
            repoName = "FilePipe",
            repoOwner = "bikram-agarwal",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = "Kotlin",
            repoUrl = "https://github.com/bikram-agarwal/FilePipe",
            installedVersion = "2.21.0",
            installedAssetName = "obtainx.apk",
            installedAssetUrl = "https://dl/obtainx.apk",
            latestVersion = "v3.14.0",
            latestAssetName = "filepipe-v3.14.0-github.apk",
            latestAssetUrl = "https://dl/filepipe-v3.14.0-github.apk",
            latestAssetSize = 1024L,
            latestReleaseId = 99L,
            latestAssetId = 990L,
            appName = "ObtainX",
            installSource = InstallSource.MANUAL,
            installedAt = 1L,
            lastCheckedAt = 1L,
            lastUpdatedAt = 1L,
            isUpdateAvailable = true,
            signingFingerprint = null,
            systemArchitecture = "arm64-v8a",
            fileExtension = "apk",
        )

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
            override suspend fun isPackageInstalled(packageName: String): Boolean = true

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

    private fun emptySerializer(): SystemInstallSerializer =
        object : SystemInstallSerializer {
            override suspend fun awaitFreeAndMarkPending(
                packageName: String,
                timeoutMs: Long,
            ) = Unit

            override fun markCompleted(packageName: String) = Unit

            override fun onAppResumed() = Unit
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
