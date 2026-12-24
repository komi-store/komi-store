package zed.rainxch.apps.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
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
import zed.rainxch.apps.domain.model.GithubRepoInfo
import zed.rainxch.apps.domain.model.ImportResult
import zed.rainxch.apps.domain.repository.AppsRepository
import zed.rainxch.apps.presentation.model.DeviceAppUi
import zed.rainxch.apps.presentation.model.InstalledAppUi
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.smart_detect.MatchingPreview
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
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import java.lang.reflect.Proxy
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LongMethod")
class DialogProbeCancellationTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        appScope.cancel()
    }

    @Test
    fun dismissLinkSheetCancelsInFlightDeviceAppLoadAndRepoValidation() =
        runBlocking {
            val deviceLoadEntered = CompletableDeferred<Unit>()
            val deviceLoadCancelled = CompletableDeferred<Boolean>()
            val validateEntered = CompletableDeferred<Unit>()
            val validateCancelled = CompletableDeferred<Boolean>()

            val appsRepo =
                object : AppsRepository {
                    override suspend fun getApps(): Flow<List<InstalledApp>> = flowOf(emptyList())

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

                    override suspend fun getDeviceApps(): List<DeviceApp> {
                        deviceLoadEntered.complete(Unit)
                        try {
                            delay(60_000L)
                        } catch (e: CancellationException) {
                            deviceLoadCancelled.complete(true)
                            throw e
                        }
                        return emptyList()
                    }

                    override suspend fun getTrackedPackageNames(): Set<String> = emptySet()

                    override suspend fun fetchRepoInfo(
                        owner: String,
                        repo: String,
                        sourceHost: String?,
                    ): GithubRepoInfo? {
                        validateEntered.complete(Unit)
                        try {
                            delay(60_000L)
                        } catch (e: CancellationException) {
                            validateCancelled.complete(true)
                            throw e
                        }
                        return null
                    }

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

            val vm = createAppsViewModel(appsRepo = appsRepo)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.onAction(AppsAction.OnAddByLinkClick)
                withTimeout(5_000L) { deviceLoadEntered.await() }

                vm.onAction(AppsAction.OnDismissLinkSheet)
                assertTrue(withTimeout(5_000L) { deviceLoadCancelled.await() })
                assertFalse(withTimeout(5_000L) { vm.state.first { !it.showLinkSheet } }.showLinkSheet)

                vm.onAction(
                    AppsAction.OnDeviceAppSelected(
                        DeviceAppUi(
                            packageName = "com.acme.tool",
                            appName = "Tool",
                            versionName = "1.0",
                            versionCode = 1L,
                            signingFingerprint = null,
                        ),
                    ),
                )
                vm.onAction(AppsAction.OnRepoUrlChanged("https://github.com/acme/tool"))
                vm.onAction(AppsAction.OnValidateAndLinkRepo)
                withTimeout(5_000L) { validateEntered.await() }

                vm.onAction(AppsAction.OnDismissLinkSheet)
                assertTrue(withTimeout(5_000L) { validateCancelled.await() })
                assertFalse(withTimeout(5_000L) { vm.state.first { !it.isValidatingRepo } }.isValidatingRepo)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun dismissVariantPickerCancelsInFlightPreviewProbe() =
        runBlocking {
            val previewEntered = CompletableDeferred<Unit>()
            val previewCancelled = CompletableDeferred<Boolean>()

            val baseProxy =
                Proxy.newProxyInstance(
                    InstalledAppsRepository::class.java.classLoader,
                    arrayOf(InstalledAppsRepository::class.java),
                ) { _, method, _ ->
                    when (method.name) {
                        "getAllInstalledApps" -> flowOf(emptyList<InstalledApp>())
                        else -> null
                    }
                } as InstalledAppsRepository

            val installedRepo =
                object : InstalledAppsRepository by baseProxy {
                    override suspend fun previewMatchingAssets(
                        owner: String,
                        repo: String,
                        regex: String?,
                        includePreReleases: Boolean,
                        fallbackToOlderReleases: Boolean,
                    ): MatchingPreview {
                        previewEntered.complete(Unit)
                        try {
                            delay(60_000L)
                        } catch (e: CancellationException) {
                            previewCancelled.complete(true)
                            throw e
                        }
                        return MatchingPreview(release = null, matchedAssets = emptyList())
                    }
                }

            val appsRepo =
                Proxy.newProxyInstance(
                    AppsRepository::class.java.classLoader,
                    arrayOf(AppsRepository::class.java),
                ) { _, method, _ ->
                    when (method.name) {
                        "getApps" -> flowOf(emptyList<InstalledApp>())
                        else -> null
                    }
                } as AppsRepository

            val vm = createAppsViewModel(appsRepo = appsRepo, installedRepoOverride = installedRepo)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                vm.onAction(AppsAction.OnOpenVariantPicker(sampleAppUi()))
                withTimeout(5_000L) { previewEntered.await() }

                vm.onAction(AppsAction.OnDismissVariantPicker)
                assertTrue(withTimeout(5_000L) { previewCancelled.await() })
                val settled =
                    withTimeout(5_000L) {
                        vm.state.first { it.variantPickerApp == null && !it.variantPickerLoading }
                    }
                assertNull(settled.variantPickerApp)
                assertFalse(settled.variantPickerLoading)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    private fun createAppsViewModel(
        appsRepo: AppsRepository,
        installedRepoOverride: InstalledAppsRepository? = null,
    ): AppsViewModel {
        val installedRepo =
            installedRepoOverride
                ?: Proxy.newProxyInstance(
                    InstalledAppsRepository::class.java.classLoader,
                    arrayOf(InstalledAppsRepository::class.java),
                ) { _, method, _ ->
                    when (method.name) {
                        "getAllInstalledApps" -> flowOf(emptyList<InstalledApp>())
                        else -> null
                    }
                } as InstalledAppsRepository

        val updateTasks =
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

        val tweaksRepo =
            Proxy.newProxyInstance(
                TweaksRepository::class.java.classLoader,
                arrayOf(TweaksRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAppsSortRule" -> flowOf(null)
                    "getCustomForgeHosts" -> flowOf(emptySet<String>())
                    else -> emptyFlow<Any>()
                }
            } as TweaksRepository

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
            Proxy.newProxyInstance(
                Installer::class.java.classLoader,
                arrayOf(Installer::class.java),
            ) { _, _, _ -> false } as Installer
        val downloader =
            Proxy.newProxyInstance(
                Downloader::class.java.classLoader,
                arrayOf(Downloader::class.java),
            ) { _, _, _ -> null } as Downloader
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
        )
    }

    private fun sampleAppUi(): InstalledAppUi =
        InstalledAppUi(
            packageName = "com.acme.app",
            repoId = 1L,
            repoName = "app",
            repoOwner = "acme",
            repoOwnerAvatarUrl = "https://example.invalid/a.png",
            repoDescription = null,
            primaryLanguage = "Kotlin",
            repoUrl = "https://github.com/acme/app",
            installedVersion = "1.0.0",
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
