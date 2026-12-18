package zed.rainxch.apps.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.apps.domain.model.GithubRepoInfo
import zed.rainxch.apps.domain.model.ImportResult
import zed.rainxch.apps.domain.repository.AppsRepository
import zed.rainxch.apps.presentation.model.UpdateState
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubRelease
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
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LongMethod")
class AppsDownloadBarSettlementTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        appScope.cancel()
    }

    @Test
    fun upToDateRowClearsDownloadingBarAndProgressRegardlessOfDbAndDismissOrder() =
        runBlocking {
            val dbAppsFlow = MutableStateFlow(listOf(sampleApp(isUpdateAvailable = true)))
            val orchestrator = MutableOrchestrator()
            val vm = createAppsViewModel(dbAppsFlow, orchestrator)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                // Phase 1 (forward order): Downloading 85% -> DB emits up-to-date -> orchestrator dismisses.
                orchestrator.put(sampleDownload(PKG, DownloadStage.Downloading, progressPercent = 85))
                withTimeout(5_000L) {
                    while (vm.state.value.apps
                            .firstOrNull()
                            ?.updateState !is UpdateState.Downloading
                    ) {
                        delay(10L)
                    }
                }

                dbAppsFlow.value = listOf(sampleApp(isUpdateAvailable = false))
                delay(40L)
                orchestrator.dismiss(PKG)

                withTimeout(5_000L) {
                    while (true) {
                        val state = vm.state.value
                        val row = state.apps.firstOrNull { it.installedApp.packageName == PKG }
                        val inIdle = state.idleGroups.flatMap { it.items }.any { it.installedApp.packageName == PKG }
                        val isRowIdle = row != null && row.updateState == UpdateState.Idle && row.downloadProgress == null
                        if (isRowIdle && inIdle) {
                            break
                        }
                        delay(10L)
                    }
                }
                delay(40L)
                val settledForward =
                    vm.state.value.apps
                        .single { it.installedApp.packageName == PKG }
                assertEquals(UpdateState.Idle, settledForward.updateState)
                assertNull(settledForward.downloadProgress)
                assertFalse(settledForward.isBusy)
                assertTrue(
                    vm.state.value.inProgressDownloads
                        .isEmpty(),
                )

                // Phase 2 (reverse order): Downloading 70% -> orchestrator dismisses first -> DB emits up-to-date.
                dbAppsFlow.value = listOf(sampleApp(isUpdateAvailable = true))
                orchestrator.put(sampleDownload(PKG, DownloadStage.Downloading, progressPercent = 70))
                withTimeout(5_000L) {
                    while (vm.state.value.apps
                            .firstOrNull()
                            ?.updateState !is UpdateState.Downloading
                    ) {
                        delay(10L)
                    }
                }

                orchestrator.dismiss(PKG)
                dbAppsFlow.value = listOf(sampleApp(isUpdateAvailable = false))

                withTimeout(5_000L) {
                    while (true) {
                        val row =
                            vm.state.value.apps
                                .firstOrNull { it.installedApp.packageName == PKG }
                        if (row != null && row.updateState == UpdateState.Idle && row.downloadProgress == null) break
                        delay(10L)
                    }
                }
                delay(40L)
                val settledReverse =
                    vm.state.value.apps
                        .single { it.installedApp.packageName == PKG }
                assertEquals(UpdateState.Idle, settledReverse.updateState)
                assertNull(settledReverse.downloadProgress)
                assertFalse(settledReverse.isBusy)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun completedAliasKeyAdoptedBySettledDbRowIsDismissedAutomatically() =
        runBlocking {
            val dbAppsFlow =
                MutableStateFlow(
                    listOf(
                        sampleApp(isUpdateAvailable = false).copy(
                            installedVersion = "v2.0.0",
                            installedAssetName = "acme.apk",
                        ),
                    ),
                )
            val orchestrator = MutableOrchestrator()
            val vm = createAppsViewModel(dbAppsFlow, orchestrator)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                orchestrator.put(
                    sampleDownload("acme/app", DownloadStage.Completed, progressPercent = 100).copy(
                        releaseTag = "v2.0.0",
                        assetName = "acme.apk",
                    ),
                )
                withTimeout(5_000L) {
                    while ("acme/app" !in orchestrator.dismissedKeys) delay(10L)
                }
                assertTrue("acme/app" in orchestrator.dismissedKeys)
                assertNull(orchestrator.downloads.value["acme/app"])
                assertTrue(
                    vm.state.value.inProgressDownloads
                        .isEmpty(),
                )
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    private fun createAppsViewModel(
        dbAppsFlow: MutableStateFlow<List<InstalledApp>>,
        orchestrator: DownloadOrchestrator,
    ): AppsViewModel {
        val appsRepo =
            object : AppsRepository {
                override suspend fun getApps(): Flow<List<InstalledApp>> = dbAppsFlow

                override suspend fun openApp(
                    installedApp: InstalledApp,
                    onCantLaunchApp: () -> Unit,
                ) = Unit

                override suspend fun getLatestRelease(
                    owner: String,
                    repo: String,
                    includePreReleases: Boolean,
                    sourceHost: String?,
                ): GithubRelease? = null

                override suspend fun getDeviceApps(): List<DeviceApp> = emptyList()

                override suspend fun getTrackedPackageNames(): Set<String> = emptySet()

                override suspend fun fetchRepoInfo(
                    owner: String,
                    repo: String,
                    sourceHost: String?,
                ): GithubRepoInfo? = null

                override suspend fun linkAppToRepo(
                    deviceApp: DeviceApp,
                    repoInfo: GithubRepoInfo,
                    assetFilterRegex: String?,
                    fallbackToOlderReleases: Boolean,
                    pickedAssetName: String?,
                    pickedAssetSiblingCount: Int,
                    pickedAssetReleaseTag: String?,
                    preferredAssetVariant: String?,
                    preferredAssetTokens: String?,
                    assetGlobPattern: String?,
                    pickedAssetIndex: Int?,
                    sourceHost: String?,
                ) = Unit

                override suspend fun exportApps(): String = "{}"

                override suspend fun exportObtainium(): String = "{}"

                override suspend fun importApps(json: String): ImportResult =
                    ImportResult(
                        imported = 0,
                        skipped = 0,
                        failed = 0,
                        skippedItems = persistentListOf(),
                        failedItems = persistentListOf(),
                        importedItems = persistentListOf(),
                    )
            }
        val installedRepo =
            Proxy.newProxyInstance(
                InstalledAppsRepository::class.java.classLoader,
                arrayOf(InstalledAppsRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAllInstalledApps" -> dbAppsFlow
                    else -> null
                }
            } as InstalledAppsRepository
        val packageMonitor =
            object : PackageMonitor {
                override suspend fun isPackageInstalled(packageName: String): Boolean = true

                override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? = null

                override suspend fun getAllInstalledPackageNames(): Set<String> = setOf(PKG)

                override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

                override fun canEnumerateInstalledPackages(): Boolean = false
            }
        val updateTasks =
            object : UpdateTasks {
                override suspend fun checkWindow(
                    packageName: String,
                    demand: TaskDemand,
                    userInitiated: Boolean,
                ): TaskHandle<zed.rainxch.core.domain.model.update.UpdateCheckResult> = error("unused")

                override suspend fun checkAll(
                    demand: TaskDemand,
                    userInitiated: Boolean,
                ): TaskHandle<UpdateSummary> = error("unused")

                override suspend fun cancelWindow(packageName: String) = Unit

                override suspend fun cancelAll() = Unit

                override suspend fun resetSoftState() = Unit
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
        val tweaksRepo =
            Proxy.newProxyInstance(
                TweaksRepository::class.java.classLoader,
                arrayOf(TweaksRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAppsSortRule" -> flowOf("NAME")
                    "getCustomForgeHosts" -> flowOf(emptySet<String>())
                    else -> emptyFlow<Any>()
                }
            } as TweaksRepository
        val externalImportRepo =
            Proxy.newProxyInstance(
                ExternalImportRepository::class.java.classLoader,
                arrayOf(ExternalImportRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "pendingCandidateCountFlow" -> flowOf(0)
                    else -> emptyFlow<Any>()
                }
            } as ExternalImportRepository
        val reviewsRepo =
            Proxy.newProxyInstance(
                ReviewsRepository::class.java.classLoader,
                arrayOf(ReviewsRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getChanges" -> emptyFlow<Any>()
                    else -> Result.success(emptyMap<Any, Any>())
                }
            } as ReviewsRepository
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
            Proxy.newProxyInstance(Installer::class.java.classLoader, arrayOf(Installer::class.java)) { _, _, _ -> false } as Installer
        val downloader =
            Proxy.newProxyInstance(Downloader::class.java.classLoader, arrayOf(Downloader::class.java)) { _, _, _ -> null } as Downloader
        val shareManager =
            Proxy.newProxyInstance(
                ShareManager::class.java.classLoader,
                arrayOf(ShareManager::class.java),
            ) { _, _, _ -> Unit } as ShareManager

        return AppsViewModel(
            appsRepository = appsRepo,
            installer = installer,
            downloader = downloader,
            installedAppsRepository = installedRepo,
            updateTasks = updateTasks,
            syncInstalledAppsUseCase = SyncInstalledAppsUseCase(packageMonitor, installedRepo, Platform.ANDROID, logger),
            logger = logger,
            shareManager = shareManager,
            tweaksRepository = tweaksRepo,
            downloadOrchestrator = orchestrator,
            externalImportRepository = externalImportRepo,
            systemInstallSerializer = serializer,
            reviewsRepository = reviewsRepo,
            appScope = appScope,
            progressCoalesceWindowMs = 1L,
        )
    }

    private fun sampleApp(isUpdateAvailable: Boolean): InstalledApp =
        InstalledApp(
            packageName = PKG,
            repoId = 10L,
            repoName = "app",
            repoOwner = "acme",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = "Kotlin",
            repoUrl = "https://github.com/acme/app",
            installedVersion = if (isUpdateAvailable) "v1.0.0" else "v2.0.0",
            installedAssetName = "acme.apk",
            installedAssetUrl = "https://example.invalid/acme.apk",
            latestVersion = "v2.0.0",
            latestAssetName = "acme.apk",
            latestAssetUrl = "https://example.invalid/acme.apk",
            latestAssetSize = 1024L,
            appName = "Acme App",
            installSource = InstallSource.THIS_APP,
            installedAt = 1L,
            lastCheckedAt = 1L,
            lastUpdatedAt = 1L,
            isUpdateAvailable = isUpdateAvailable,
            signingFingerprint = null,
            systemArchitecture = "arm64-v8a",
            fileExtension = "apk",
            isPendingInstall = false,
        )

    private fun sampleDownload(
        key: String,
        stage: DownloadStage,
        progressPercent: Int?,
    ): OrchestratedDownload =
        OrchestratedDownload(
            id = "id-$key",
            packageName = key,
            repoOwner = "acme",
            repoName = "app",
            repoId = 10L,
            displayAppName = "Acme App",
            assetName = "acme.apk",
            assetSize = 1024L,
            downloadUrl = "https://example.invalid/acme.apk",
            releaseTag = "v2.0.0",
            filePath = null,
            installPolicy = InstallPolicy.InstallWhileForeground,
            stage = stage,
            progressPercent = progressPercent,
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

    private class MutableOrchestrator : DownloadOrchestrator {
        private val _downloads = MutableStateFlow<Map<String, OrchestratedDownload>>(emptyMap())
        override val downloads: StateFlow<Map<String, OrchestratedDownload>> = _downloads
        val dismissedKeys = CopyOnWriteArrayList<String>()

        fun put(entry: OrchestratedDownload) {
            _downloads.value = _downloads.value + (entry.packageName to entry)
        }

        override fun observe(packageName: String): Flow<OrchestratedDownload?> = _downloads.map { it[packageName] }

        override suspend fun enqueue(spec: DownloadSpec): String = spec.packageName

        override suspend fun downgradeToDeferred(packageName: String) = Unit

        override suspend fun cancel(packageName: String) = Unit

        override suspend fun resume(packageName: String) = Unit

        override suspend fun retry(packageName: String) = Unit

        override suspend fun discard(packageName: String) = Unit

        override suspend fun installPending(packageName: String): InstallOutcome? = null

        override fun dismiss(packageName: String) {
            dismissedKeys += packageName
            _downloads.value = _downloads.value - packageName
        }
    }

    private companion object {
        const val PKG = "com.acme.app"
    }
}
