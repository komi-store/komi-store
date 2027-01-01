package zed.rainxch.apps.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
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
import zed.rainxch.apps.domain.repository.AppsRepository
import zed.rainxch.apps.presentation.mappers.AppsDerivationInput
import zed.rainxch.apps.presentation.mappers.AppsListDeriver
import zed.rainxch.apps.presentation.mappers.VersionedAppsDerivedOutput
import zed.rainxch.apps.presentation.mappers.toUi
import zed.rainxch.apps.presentation.model.AppItem
import zed.rainxch.apps.presentation.model.AppSortRule
import zed.rainxch.apps.presentation.model.DeviceAppUi
import zed.rainxch.apps.presentation.model.GithubAssetUi
import zed.rainxch.apps.presentation.model.InstalledAppUi
import zed.rainxch.apps.presentation.model.UpdateState
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.ReviewsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.UpdateTasks
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.SystemInstallReconcileItem
import zed.rainxch.core.domain.system.SystemInstallReconcileOutcome
import zed.rainxch.core.domain.system.SystemInstallReconcileResult
import zed.rainxch.core.domain.system.SystemInstallReconciler
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.use_cases.RemovedLibraryApp
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LongMethod", "LargeClass")
class AppsListDeriverTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        appScope.cancel()
    }

    @Test
    fun ui_maps_really_installed_from_domain_for_staged_update_and_placeholder() {
        val stagedUpdate =
            sampleDomainApp("com.demo.alpha", "Alpha App", repoId = 10L, isUpdateAvailable = true)
                .copy(isPendingInstall = true)
        val placeholder =
            sampleDomainApp("com.demo.placeholder", "Placeholder App", repoId = 30L, isUpdateAvailable = false)
                .copy(isPendingInstall = true, installedVersion = "", installedAssetName = null, installedAssetUrl = null)
        assertTrue(stagedUpdate.toUi().isReallyInstalled)
        assertFalse(placeholder.toUi().isReallyInstalled)
        assertTrue(placeholder.toUi().copy(isPendingInstall = false).isReallyInstalled)
        assertTrue(stagedUpdate.toUi().copy(isPendingInstall = true).isReallyInstalled)
    }

    @Test
    fun deriverFiltersSortsBucketsAndAppliesProgressPatchWithoutReRunningDerive() {
        val deriveCount = AtomicInteger(0)
        val deriver = AppsListDeriver(onFullDerive = { deriveCount.incrementAndGet() })

        val pendingItem =
            sampleAppItem(
                packageName = "com.demo.pending",
                appName = "Pending App",
                repoId = 1L,
                isPendingInstall = true,
                pendingInstallFilePath = "/tmp/pending.apk",
            )
        val updateItem =
            sampleAppItem(
                packageName = "com.demo.update",
                appName = "Update App",
                repoId = 2L,
                isUpdateAvailable = true,
            )
        val idleItem =
            sampleAppItem(
                packageName = "com.demo.idle",
                appName = "Alpha Idle",
                repoId = 3L,
                isUpdateAvailable = false,
            )
        val hiddenItem =
            sampleAppItem(
                packageName = "com.demo.hidden",
                appName = "Hidden App",
                repoId = 4L,
                isUpdateAvailable = false,
            )

        val input =
            AppsDerivationInput(
                apps = persistentListOf(idleItem, pendingItem, updateItem, hiddenItem),
                searchQuery = "",
                sortRule = AppSortRule.Name,
                deviceApps =
                    persistentListOf(
                        DeviceAppUi("com.z", "Zebra", "1.0", 1L, null),
                        DeviceAppUi("com.a", "Alpha", "1.0", 1L, null),
                    ),
                deviceAppSearchQuery = "alp",
                linkInstallableAssets =
                    persistentListOf(
                        GithubAssetUi(1L, "app-arm64.apk", "application/vnd.android.package-archive", 10L, "u1"),
                        GithubAssetUi(2L, "app-x86.apk", "application/vnd.android.package-archive", 10L, "u2"),
                    ),
                linkAssetFilter = "arm64",
                hiddenRowPackages = persistentSetOf("com.demo.hidden"),
            )

        val derived = deriver.derive(input)
        assertEquals(1, deriveCount.get())
        assertEquals(listOf("com.demo.pending"), derived.pendingApps.map { it.installedApp.packageName })
        assertEquals(listOf("com.demo.update"), derived.updateApps.map { it.installedApp.packageName })
        assertEquals(listOf("com.demo.idle"), derived.idleApps.map { it.installedApp.packageName })
        assertEquals(listOf("com.a"), derived.filteredDeviceApps.map { it.packageName })
        assertEquals(listOf("app-arm64.apk"), derived.filteredLinkAssets.map { it.name })

        val baseState = AppsState(apps = input.apps)
        for (pct in listOf(10, 25, 50, 75, 95)) {
            val patched =
                deriver.applyDerivedAndProgress(
                    base = baseState,
                    derived = derived,
                    progressByPackage = mapOf("com.demo.update" to pct),
                )
            assertEquals(pct, patched.updateApps.single().downloadProgress)
            assertEquals(
                pct,
                patched.updateGroups
                    .single()
                    .items
                    .single()
                    .downloadProgress,
            )
            assertNull(patched.idleApps.single().downloadProgress)
        }
        assertEquals(1, deriveCount.get(), "Applying progress patches must never re-run full derivation")
    }

    @Test
    fun appsViewModelOffloadsDerivationAndProgressUpdatesDoNotTriggerFullRederive() =
        runBlocking {
            val deriveCount = AtomicInteger(0)
            val deriveThreads = CopyOnWriteArrayList<String>()
            val executor =
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "apps-deriver-worker").apply { isDaemon = true }
                }
            val workerDispatcher = executor.asCoroutineDispatcher()
            val deriver =
                AppsListDeriver(
                    onFullDerive = {
                        deriveCount.incrementAndGet()
                        deriveThreads += Thread.currentThread().name
                    },
                )

            val appsFlow =
                MutableStateFlow(
                    listOf(
                        sampleDomainApp("com.demo.alpha", "Alpha App", repoId = 10L, isUpdateAvailable = true),
                        sampleDomainApp("com.demo.beta", "Beta App", repoId = 20L, isUpdateAvailable = false),
                    ),
                )
            val downloadsFlow = MutableStateFlow<Map<String, OrchestratedDownload>>(emptyMap())

            val vm =
                createAppsViewModel(
                    appsFlow = appsFlow,
                    downloadsFlow = downloadsFlow,
                    derivationDispatcher = workerDispatcher,
                    listDeriver = deriver,
                    progressCoalesceWindowMs = 15L,
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }

            try {
                withTimeout(5_000L) {
                    while (vm.state.value.filteredApps.size < 2) delay(10L)
                }
                assertTrue(
                    deriveThreads.any { it.startsWith("apps-deriver-worker") },
                    "Full derivation must run on injected background derivationDispatcher, actual=$deriveThreads",
                )

                downloadsFlow.value =
                    mapOf(
                        "com.demo.alpha" to
                            sampleOrchestratedDownload(
                                packageName = "com.demo.alpha",
                                stage = DownloadStage.Downloading,
                                progress = 1,
                            ),
                    )
                withTimeout(5_000L) {
                    while (vm.state.value.apps
                            .first { it.installedApp.packageName == "com.demo.alpha" }
                            .downloadProgress != 1
                    ) {
                        delay(10L)
                    }
                }
                delay(40L)
                val baselineAfterStageTransition = deriveCount.get()

                for (pct in 5..95 step 5) {
                    downloadsFlow.value =
                        mapOf(
                            "com.demo.alpha" to
                                sampleOrchestratedDownload(
                                    packageName = "com.demo.alpha",
                                    stage = DownloadStage.Downloading,
                                    progress = pct,
                                ),
                        )
                }
                withTimeout(5_000L) {
                    while (vm.state.value.apps
                            .first { it.installedApp.packageName == "com.demo.alpha" }
                            .downloadProgress != 95
                    ) {
                        delay(10L)
                    }
                }
                assertEquals(
                    baselineAfterStageTransition,
                    deriveCount.get(),
                    "High-frequency download progress updates must not trigger full list re-derivation",
                )

                vm.onAction(AppsAction.OnSearchChange("Beta"))
                withTimeout(5_000L) {
                    while (vm.state.value.filteredApps
                            .map { it.installedApp.packageName } != listOf("com.demo.beta")
                    ) {
                        delay(10L)
                    }
                }
                assertTrue(deriveCount.get() > baselineAfterStageTransition)
            } finally {
                collectJob.cancel()
                store.clear()
                executor.shutdownNow()
            }
        }

    @Test
    fun coldStartWithCachedDbAppsRendersBeforeSlowSyncAndNeverFlashesEmptyState() =
        runBlocking {
            val syncEntered = CompletableDeferred<Unit>()
            val releaseSync = CompletableDeferred<Unit>()
            val workerPaused = java.util.concurrent.CountDownLatch(1)
            val releaseWorker = java.util.concurrent.CountDownLatch(1)
            val executor =
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "apps-cold-start-deriver").apply { isDaemon = true }
                }
            val workerDispatcher = executor.asCoroutineDispatcher()
            val blockingPackageMonitor =
                object : PackageMonitor {
                    override suspend fun isPackageInstalled(packageName: String): Boolean = true

                    override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? = null

                    override suspend fun getAllInstalledPackageNames(): Set<String> {
                        val _ = syncEntered.complete(Unit)
                        releaseSync.await()
                        return setOf("com.demo.alpha", "com.demo.beta")
                    }

                    override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

                    override fun canEnumerateInstalledPackages(): Boolean = true
                }

            val cachedApps =
                listOf(
                    sampleDomainApp("com.demo.alpha", "Alpha App", repoId = 10L, isUpdateAvailable = true),
                    sampleDomainApp("com.demo.beta", "Beta App", repoId = 20L, isUpdateAvailable = false),
                )
            val appsFlow = MutableStateFlow<List<InstalledApp>>(emptyList())
            val downloadsFlow = MutableStateFlow<Map<String, OrchestratedDownload>>(emptyMap())
            val vm =
                createAppsViewModel(
                    appsFlow = appsFlow,
                    downloadsFlow = downloadsFlow,
                    derivationDispatcher = workerDispatcher,
                    listDeriver = AppsListDeriver(),
                    progressCoalesceWindowMs = 10L,
                    customPackageMonitor = blockingPackageMonitor,
                    syncAppsFlow = flowOf(cachedApps),
                )
            assertTrue(vm.state.value.isLoading, "Initial frame before collection must start in loading state")

            val store = attachToStore(vm)
            val observedFrames = CopyOnWriteArrayList<AppsState>()
            val collectJob =
                launch {
                    vm.state.collect { frame ->
                        observedFrames += frame
                    }
                }

            try {
                withTimeout(5_000L) { syncEntered.await() }
                delay(40L)
                assertTrue(
                    vm.state.value.isLoading,
                    "Empty DB while initial sync is in flight must stay in loading state",
                )
                assertTrue(
                    observedFrames.none { !it.isLoading && it.filteredApps.isEmpty() },
                    "Must never flash false empty state while initial sync is in flight",
                )

                executor.execute {
                    workerPaused.countDown()
                    val _ = releaseWorker.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
                assertTrue(workerPaused.await(5, java.util.concurrent.TimeUnit.SECONDS))

                appsFlow.value = cachedApps
                withTimeout(5_000L) {
                    while (vm.state.value.apps.size != 2) {
                        delay(10L)
                    }
                }
                delay(30L)
                assertTrue(
                    vm.state.value.isLoading,
                    "While background derivation has not caught up to non-empty DB list, isLoading must stay true",
                )
                assertTrue(
                    observedFrames.none { !it.isLoading && it.filteredApps.isEmpty() },
                    "Async derivation catch-up gap must never emit !isLoading with empty filteredApps",
                )

                releaseWorker.countDown()
                withTimeout(5_000L) {
                    while (vm.state.value.isLoading || vm.state.value.filteredApps.size != 2) {
                        delay(10L)
                    }
                }
                assertFalse(releaseSync.isCompleted, "Cached DB list must render before slow syncInstalledAppsUseCase finishes")
                assertEquals(2, vm.state.value.filteredApps.size)

                val _ = releaseSync.complete(Unit)
                delay(40L)
                assertTrue(
                    observedFrames.none { !it.isLoading && it.filteredApps.isEmpty() },
                    "Zero frames may satisfy !isLoading && filteredApps.isEmpty() when cached apps exist: $observedFrames",
                )
            } finally {
                releaseWorker.countDown()
                val _ = releaseSync.complete(Unit)
                collectJob.cancel()
                store.clear()
                val _ = executor.shutdownNow()
            }
        }

    @Test
    fun reconcileAndApplyProgressDropsDeletedAndHiddenRowsAndAppliesLatestUpdateStateImmediately() {
        val deriver = AppsListDeriver()
        val alphaDownloading =
            sampleAppItem(
                packageName = "com.demo.alpha",
                appName = "Alpha App",
                repoId = 10L,
                isUpdateAvailable = true,
            ).copy(updateState = UpdateState.Downloading, downloadProgress = 40)
        val betaUpdate =
            sampleAppItem(
                packageName = "com.demo.beta",
                appName = "Beta App",
                repoId = 20L,
                isUpdateAvailable = true,
            )

        val oldInput =
            AppsDerivationInput(
                apps = persistentListOf(alphaDownloading, betaUpdate),
                searchQuery = "",
                sortRule = AppSortRule.Name,
                deviceApps = persistentListOf(),
                deviceAppSearchQuery = "",
                linkInstallableAssets = persistentListOf(),
                linkAssetFilter = "",
                hiddenRowPackages = persistentSetOf(),
            )
        val oldVersioned = VersionedAppsDerivedOutput(input = oldInput, output = deriver.derive(oldInput))

        val alphaErrored =
            alphaDownloading.copy(
                updateState = UpdateState.Error("network failed"),
                downloadProgress = null,
                error = "network failed",
            )
        val newerBase =
            AppsState(
                apps = persistentListOf(alphaErrored),
                hiddenRowPackages = persistentSetOf(),
            )

        val reconciled =
            deriver.reconcileAndApplyProgress(
                base = newerBase,
                versioned = oldVersioned,
                progressByPackage = emptyMap(),
            )

        assertEquals(listOf("com.demo.alpha"), reconciled.filteredApps.map { it.installedApp.packageName })
        assertEquals(listOf("com.demo.alpha"), reconciled.updateApps.map { it.installedApp.packageName })
        assertEquals(
            listOf("com.demo.alpha"),
            reconciled.updateGroups.flatMap { g -> g.items.map { it.installedApp.packageName } },
        )
        assertEquals(UpdateState.Error("network failed"), reconciled.updateApps.single().updateState)
        assertNull(reconciled.updateApps.single().downloadProgress)
    }

    @Test
    fun appsViewModelSlowDerivationCancelsStaleWorkAndNeverResurrectsDeletedApp() =
        runBlocking {
            val blockSlowDerive = AtomicInteger(0)
            val slowEntered = CompletableDeferred<Unit>()
            val releaseSlow = CompletableDeferred<Unit>()
            val executor =
                Executors.newFixedThreadPool(2) { runnable ->
                    Thread(runnable, "apps-slow-deriver").apply { isDaemon = true }
                }
            val workerDispatcher = executor.asCoroutineDispatcher()
            val deriver =
                AppsListDeriver(
                    onFullDerive = {
                        if (blockSlowDerive.compareAndSet(1, 2)) {
                            slowEntered.complete(Unit)
                            runBlocking { releaseSlow.await() }
                        }
                    },
                )

            val alpha = sampleDomainApp("com.demo.alpha", "Alpha App", repoId = 10L, isUpdateAvailable = true)
            val beta = sampleDomainApp("com.demo.beta", "Beta App", repoId = 20L, isUpdateAvailable = true)
            val appsFlow = MutableStateFlow(listOf(alpha, beta))
            val downloadsFlow = MutableStateFlow<Map<String, OrchestratedDownload>>(emptyMap())

            val vm =
                createAppsViewModel(
                    appsFlow = appsFlow,
                    downloadsFlow = downloadsFlow,
                    derivationDispatcher = workerDispatcher,
                    listDeriver = deriver,
                    progressCoalesceWindowMs = 15L,
                )
            val store = attachToStore(vm)
            val observedSnapshots = CopyOnWriteArrayList<List<String>>()
            val collectJob =
                launch {
                    vm.state.collect { snapshot ->
                        observedSnapshots += snapshot.updateApps.map { it.installedApp.packageName }
                    }
                }

            try {
                withTimeout(5_000L) {
                    while (vm.state.value.updateApps.size < 2) delay(10L)
                }

                blockSlowDerive.set(1)
                appsFlow.value = listOf(alpha.copy(latestVersion = "2.1.0"), beta)
                withTimeout(5_000L) { slowEntered.await() }

                appsFlow.value = listOf(beta)
                withTimeout(5_000L) {
                    while (vm.state.value.updateApps
                            .map { it.installedApp.packageName } != listOf("com.demo.beta")
                    ) {
                        delay(10L)
                    }
                }

                val countAfterDelete = observedSnapshots.size
                releaseSlow.complete(Unit)
                delay(80L)

                val postDeleteSnapshots = observedSnapshots.drop(countAfterDelete)
                assertTrue(
                    postDeleteSnapshots.none { "com.demo.alpha" in it },
                    "Stale slow derivation resurrected deleted app: $postDeleteSnapshots",
                )
                assertEquals(
                    listOf("com.demo.beta"),
                    vm.state.value.updateApps
                        .map { it.installedApp.packageName },
                )
                assertEquals(
                    listOf("com.demo.beta"),
                    vm.state.value.updateGroups
                        .flatMap { g -> g.items.map { it.installedApp.packageName } },
                )
            } finally {
                releaseSlow.complete(Unit)
                collectJob.cancel()
                store.clear()
                executor.shutdownNow()
            }
        }

    @Test
    fun duplicateRowsAreDeduplicatedBeforeBucketsAndLazyListGroups() {
        val duplicate = sampleAppItem("com.demo.alpha", "Alpha App", repoId = 10L, isUpdateAvailable = true)
        val input =
            AppsDerivationInput(
                apps = persistentListOf(duplicate, duplicate.copy(installedApp = duplicate.installedApp.copy(appName = "Alpha duplicate"))),
                searchQuery = "",
                sortRule = AppSortRule.Name,
                deviceApps = persistentListOf(),
                deviceAppSearchQuery = "",
                linkInstallableAssets = persistentListOf(),
                linkAssetFilter = "",
                hiddenRowPackages = persistentSetOf(),
            )
        val output = AppsListDeriver().derive(input)
        assertEquals(listOf("com.demo.alpha"), output.filteredApps.map { it.installedApp.packageName })
        assertEquals(listOf("com.demo.alpha"), output.updateApps.map { it.installedApp.packageName })
        assertEquals(
            listOf("com.demo.alpha"),
            output.updateGroups.flatMap { group -> group.items.map { it.installedApp.packageName } },
        )
    }

    @Test
    fun discardPendingInstallKeepsRowWhenSystemStillHasPackage() =
        runBlocking {
            val events = CopyOnWriteArrayList<String>()
            val pendingPath = "/tmp/com.demo.alpha.apk"
            val domain =
                sampleDomainApp("com.demo.alpha", "Alpha App", repoId = 10L, isUpdateAvailable = true)
                    .copy(isPendingInstall = true, pendingInstallFilePath = pendingPath)
            val appsFlow = MutableStateFlow(listOf(domain))
            val downloadsFlow = MutableStateFlow<Map<String, OrchestratedDownload>>(emptyMap())
            val vm =
                createAppsViewModel(
                    appsFlow = appsFlow,
                    downloadsFlow = downloadsFlow,
                    derivationDispatcher = Dispatchers.Default,
                    listDeriver = AppsListDeriver(),
                    progressCoalesceWindowMs = 15L,
                    packageInstalled = { true },
                    installedRow = { domain },
                    onDiscardParked = { _, _ -> events += "parked" },
                    onDeleteInstalled = { events += "delete" },
                    onOrchestratorDiscard = { events += "discard" },
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    while (vm.state.value.apps
                            .isEmpty()
                    ) {
                        delay(10L)
                    }
                }
                vm.onAction(
                    AppsAction.OnConfirmDiscardPendingInstall(
                        vm.state.value.apps
                            .first()
                            .installedApp,
                    ),
                )
                withTimeout(5_000L) {
                    while ("parked" !in events || "discard" !in events) delay(10L)
                }
                assertEquals(false, "delete" in events)
                assertTrue("parked" in events)
                assertTrue("discard" in events)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun undoAfterRemoveFromLibrarySavesTheRowAndRemovesTheSkip() =
        runBlocking {
            val events = CopyOnWriteArrayList<String>()
            val domain = sampleDomainApp("com.demo.alpha", "Alpha App", repoId = 10L, isUpdateAvailable = false)
            val vm =
                createAppsViewModel(
                    appsFlow = MutableStateFlow(listOf(domain)),
                    downloadsFlow = MutableStateFlow(emptyMap()),
                    derivationDispatcher = Dispatchers.Default,
                    listDeriver = AppsListDeriver(),
                    progressCoalesceWindowMs = 15L,
                    onSaveInstalled = { events += "save:${it.packageName}" },
                    onUnlink = { events += "unlink" },
                )
            val store = attachToStore(vm)
            try {
                vm.onAction(AppsAction.OnUndoRemoveFromLibrary(RemovedLibraryApp(row = domain, decision = null)))
                withTimeout(5_000L) {
                    while ("unlink" !in events) delay(10L)
                }
                assertEquals(listOf("save:com.demo.alpha", "unlink"), events.toList())
            } finally {
                store.clear()
            }
        }

    @Test
    fun removeFromLibraryDiscardsThenDeletesThenMarksTheAppRemoved() =
        runBlocking {
            val events = CopyOnWriteArrayList<String>()
            val pendingPath = "/tmp/com.demo.alpha.apk"
            val domain =
                sampleDomainApp("com.demo.alpha", "Alpha App", repoId = 10L, isUpdateAvailable = false)
                    .copy(pendingInstallFilePath = pendingPath)
            val appsFlow = MutableStateFlow(listOf(domain))
            val downloadsFlow = MutableStateFlow<Map<String, OrchestratedDownload>>(emptyMap())
            val vm =
                createAppsViewModel(
                    appsFlow = appsFlow,
                    downloadsFlow = downloadsFlow,
                    derivationDispatcher = Dispatchers.Default,
                    listDeriver = AppsListDeriver(),
                    progressCoalesceWindowMs = 15L,
                    installedRow = { domain },
                    onDiscardParked = { _, _ -> events += "parked" },
                    onDeleteInstalled = { events += "delete" },
                    onMarkRemoved = { events += "removed" },
                    onOrchestratorDiscard = { events += "discard" },
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    while (vm.state.value.apps
                            .isEmpty()
                    ) {
                        delay(10L)
                    }
                }
                val app =
                    vm.state.value.apps
                        .first()
                        .installedApp
                vm.onAction(AppsAction.OnRemoveFromLibrary(app))
                vm.onAction(AppsAction.OnConfirmRemoveFromLibrary(app))
                withTimeout(5_000L) {
                    while ("removed" !in events) delay(10L)
                }
                assertEquals(listOf("discard", "parked", "delete", "removed"), events.toList())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun discardPendingInstallDeletesUninstalledPlaceholder() =
        runBlocking {
            val events = CopyOnWriteArrayList<String>()
            val domain =
                sampleDomainApp("com.demo.placeholder", "Placeholder App", repoId = 30L, isUpdateAvailable = false)
                    .copy(
                        isPendingInstall = true,
                        installedVersion = "",
                        installedAssetName = null,
                        installedAssetUrl = null,
                    )
            val appsFlow = MutableStateFlow(listOf(domain))
            val downloadsFlow = MutableStateFlow<Map<String, OrchestratedDownload>>(emptyMap())
            val vm =
                createAppsViewModel(
                    appsFlow = appsFlow,
                    downloadsFlow = downloadsFlow,
                    derivationDispatcher = Dispatchers.Default,
                    listDeriver = AppsListDeriver(),
                    progressCoalesceWindowMs = 15L,
                    packageInstalled = { false },
                    installedRow = { domain },
                    onDeleteInstalled = { events += "delete" },
                    onOrchestratorDiscard = { events += "discard" },
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    while (vm.state.value.apps
                            .isEmpty()
                    ) {
                        delay(10L)
                    }
                }
                vm.onAction(
                    AppsAction.OnConfirmDiscardPendingInstall(
                        vm.state.value.apps
                            .first()
                            .installedApp,
                    ),
                )
                withTimeout(5_000L) {
                    while ("delete" !in events) delay(10L)
                }
                assertEquals(listOf("discard", "delete"), events.toList())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun onClearedDowngradesInstallingUiWithoutDiscarding() =
        runBlocking {
            val events = CopyOnWriteArrayList<String>()
            val domain = sampleDomainApp("com.demo.alpha", "Alpha App", repoId = 10L, isUpdateAvailable = true)
            val appsFlow = MutableStateFlow(listOf(domain))
            val downloadsFlow =
                MutableStateFlow(
                    mapOf(
                        "com.demo.alpha" to
                            sampleOrchestratedDownload(
                                packageName = "com.demo.alpha",
                                stage = DownloadStage.Installing,
                                progress = null,
                            ),
                    ),
                )
            val vm =
                createAppsViewModel(
                    appsFlow = appsFlow,
                    downloadsFlow = downloadsFlow,
                    derivationDispatcher = Dispatchers.Default,
                    listDeriver = AppsListDeriver(),
                    progressCoalesceWindowMs = 15L,
                    onOrchestratorDiscard = { events += "discard" },
                    onOrchestratorDowngrade = { events += "downgrade" },
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    while (vm.state.value.apps
                            .none { it.updateState is UpdateState.Installing }
                    ) {
                        delay(10L)
                    }
                }
                store.clear()
                withTimeout(5_000L) {
                    while ("downgrade" !in events) delay(10L)
                }
                assertEquals(listOf("downgrade"), events.toList())
            } finally {
                collectJob.cancel()
            }
        }

    @Test
    fun reconcileReturnedToParkedRollsInstallingUiBackToIdle() =
        runBlocking {
            val reconcileCalls = AtomicInteger(0)
            val domain = sampleDomainApp("com.demo.alpha", "Alpha App", repoId = 10L, isUpdateAvailable = true)
            val appsFlow = MutableStateFlow(listOf(domain))
            val downloadsFlow =
                MutableStateFlow(
                    mapOf(
                        "com.demo.alpha" to
                            sampleOrchestratedDownload(
                                packageName = "com.demo.alpha",
                                stage = DownloadStage.Installing,
                                progress = null,
                            ),
                    ),
                )
            val reconciler =
                object : SystemInstallReconciler {
                    override suspend fun reconcilePendingSystemInstalls(): SystemInstallReconcileResult {
                        reconcileCalls.incrementAndGet()
                        return SystemInstallReconcileResult(
                            listOf(
                                SystemInstallReconcileItem(
                                    packageName = "com.demo.alpha",
                                    outcome = SystemInstallReconcileOutcome.RETURNED_TO_PARKED,
                                ),
                            ),
                        )
                    }
                }
            val vm =
                createAppsViewModel(
                    appsFlow = appsFlow,
                    downloadsFlow = downloadsFlow,
                    derivationDispatcher = Dispatchers.Default,
                    listDeriver = AppsListDeriver(),
                    progressCoalesceWindowMs = 15L,
                    reconciler = reconciler,
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    while (vm.state.value.apps
                            .none { it.updateState is UpdateState.Installing }
                    ) {
                        delay(10L)
                    }
                }
                vm.onAction(AppsAction.OnLifecycleResume)
                withTimeout(5_000L) {
                    while (reconcileCalls.get() == 0 ||
                        vm.state.value.apps
                            .any { it.updateState is UpdateState.Installing }
                    ) {
                        delay(10L)
                    }
                }
                assertEquals(1, reconcileCalls.get())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun concurrentLifecycleReconcileResetsOrphanedInstallingUiIdempotently() =
        runBlocking {
            val reconcileCalls = AtomicInteger(0)
            val domain = sampleDomainApp("com.demo.alpha", "Alpha App", repoId = 10L, isUpdateAvailable = true)
            val appsFlow = MutableStateFlow(listOf(domain))
            val downloadsFlow = MutableStateFlow<Map<String, OrchestratedDownload>>(emptyMap())
            val reconciler =
                object : SystemInstallReconciler {
                    override suspend fun reconcilePendingSystemInstalls(): SystemInstallReconcileResult {
                        reconcileCalls.incrementAndGet()
                        return SystemInstallReconcileResult(
                            listOf(
                                SystemInstallReconcileItem(
                                    packageName = "com.demo.alpha",
                                    outcome = SystemInstallReconcileOutcome.STILL_PENDING,
                                ),
                            ),
                        )
                    }
                }
            val vm =
                createAppsViewModel(
                    appsFlow = appsFlow,
                    downloadsFlow = downloadsFlow,
                    derivationDispatcher = Dispatchers.Default,
                    listDeriver = AppsListDeriver(),
                    progressCoalesceWindowMs = 15L,
                    reconciler = reconciler,
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    while (vm.state.value.apps
                            .isEmpty()
                    ) {
                        delay(10L)
                    }
                }
                val updateAppState =
                    AppsViewModel::class.java.getDeclaredMethod(
                        "updateAppState",
                        String::class.java,
                        UpdateState::class.java,
                    )
                updateAppState.isAccessible = true
                // The first sync after the rows appear clears an orphaned row too, so set it until it stays.
                withTimeout(5_000L) {
                    do {
                        updateAppState.invoke(vm, "com.demo.alpha", UpdateState.Installing)
                        delay(50L)
                    } while (vm.state.value.apps
                            .none { it.updateState is UpdateState.Installing }
                    )
                }
                vm.onAction(AppsAction.OnLifecycleResume)
                vm.onAction(AppsAction.OnLifecycleResume)
                withTimeout(5_000L) {
                    while (vm.state.value.apps
                            .any { it.updateState is UpdateState.Installing }
                    ) {
                        delay(10L)
                    }
                }
                assertTrue(reconcileCalls.get() >= 1)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Suppress("CyclomaticComplexMethod")
    private fun createAppsViewModel(
        appsFlow: Flow<List<InstalledApp>>,
        downloadsFlow: MutableStateFlow<Map<String, OrchestratedDownload>>,
        derivationDispatcher: kotlinx.coroutines.CoroutineDispatcher,
        listDeriver: AppsListDeriver,
        progressCoalesceWindowMs: Long,
        packageInstalled: (String) -> Boolean = { true },
        installedRow: (String) -> InstalledApp? = { null },
        onDiscardParked: (String, String?) -> Unit = { _, _ -> },
        onDeleteInstalled: (String) -> Unit = { _ -> },
        onSaveInstalled: (InstalledApp) -> Unit = { _ -> },
        onUnlink: (String) -> Unit = { _ -> },
        onMarkRemoved: (String) -> Unit = { _ -> },
        onOrchestratorDiscard: (String) -> Unit = { _ -> },
        onOrchestratorDowngrade: (String) -> Unit = { _ -> },
        onCheckForUpdates: (String) -> Unit = { _ -> },
        reconciler: SystemInstallReconciler? = null,
        customPackageMonitor: PackageMonitor? = null,
        syncAppsFlow: Flow<List<InstalledApp>> = appsFlow,
    ): AppsViewModel {
        val appsRepo =
            Proxy.newProxyInstance(
                AppsRepository::class.java.classLoader,
                arrayOf(AppsRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getApps" -> appsFlow
                    else -> null
                }
            } as AppsRepository

        val installedAppsRepo =
            Proxy.newProxyInstance(
                InstalledAppsRepository::class.java.classLoader,
                arrayOf(InstalledAppsRepository::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getAllInstalledApps" -> {
                        syncAppsFlow
                    }

                    "getAppByPackage" -> {
                        installedRow(args[0] as String)
                    }

                    "discardParkedInstall" -> {
                        onDiscardParked(args[0] as String, args[1] as String?)
                        ParkedInstallDisposal.Discarded
                    }

                    "saveInstalledApp" -> {
                        onSaveInstalled(args[0] as InstalledApp)
                        Unit
                    }

                    "deleteInstalledApp" -> {
                        onDeleteInstalled(args[0] as String)
                        Unit
                    }

                    "checkForUpdates" -> {
                        onCheckForUpdates(args[0] as String)
                        Unit
                    }

                    else -> {
                        null
                    }
                }
            } as InstalledAppsRepository

        val packageMonitor =
            customPackageMonitor
                ?: object : PackageMonitor {
                    override suspend fun isPackageInstalled(packageName: String): Boolean = packageInstalled(packageName)

                    override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? = null

                    override suspend fun getAllInstalledPackageNames(): Set<String> = emptySet()

                    override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

                    override fun canEnumerateInstalledPackages(): Boolean = false
                }

        val tweaksRepo =
            Proxy.newProxyInstance(
                TweaksRepository::class.java.classLoader,
                arrayOf(TweaksRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAppsSortRule" -> flowOf(AppSortRule.UpdatesFirst.name)
                    "getExternalImportBannerDismissedAtCount" -> flowOf(0)
                    else -> emptyFlow<Any>()
                }
            } as TweaksRepository

        val externalImportRepo =
            Proxy.newProxyInstance(
                ExternalImportRepository::class.java.classLoader,
                arrayOf(ExternalImportRepository::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "pendingCandidateCountFlow" -> {
                        flowOf(0)
                    }

                    "unlink" -> {
                        onUnlink(args[0] as String)
                        Unit
                    }

                    "markRemoved" -> {
                        onMarkRemoved(args[0] as String)
                        Unit
                    }

                    else -> {
                        null
                    }
                }
            } as ExternalImportRepository

        val reviewsRepo =
            Proxy.newProxyInstance(
                ReviewsRepository::class.java.classLoader,
                arrayOf(ReviewsRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getSummaries" -> Result.success(emptyMap<Any, Any>())
                    else -> Result.failure<Any>(UnsupportedOperationException())
                }
            } as ReviewsRepository

        val orchestrator =
            object : DownloadOrchestrator {
                override val downloads: StateFlow<Map<String, OrchestratedDownload>> = downloadsFlow

                override fun observe(packageName: String): Flow<OrchestratedDownload?> = downloadsFlow.map { it[packageName] }

                override suspend fun enqueue(spec: DownloadSpec): String = spec.packageName

                override suspend fun downgradeToDeferred(packageName: String) = onOrchestratorDowngrade(packageName)

                override suspend fun cancel(packageName: String) = Unit

                override suspend fun resume(packageName: String) = Unit

                override suspend fun retry(packageName: String) = Unit

                override suspend fun discard(packageName: String) = onOrchestratorDiscard(packageName)

                override suspend fun installPending(packageName: String) = null

                override fun dismiss(packageName: String) = Unit
            }

        val installer =
            Proxy.newProxyInstance(
                Installer::class.java.classLoader,
                arrayOf(Installer::class.java),
            ) { _, _, _ -> null } as Installer

        val downloader =
            Proxy.newProxyInstance(
                Downloader::class.java.classLoader,
                arrayOf(Downloader::class.java),
            ) { _, _, _ -> null } as Downloader

        val updateTasks =
            Proxy.newProxyInstance(
                UpdateTasks::class.java.classLoader,
                arrayOf(UpdateTasks::class.java),
            ) { _, _, _ -> null } as UpdateTasks

        val shareManager =
            Proxy.newProxyInstance(
                ShareManager::class.java.classLoader,
                arrayOf(ShareManager::class.java),
            ) { _, _, _ -> Unit } as ShareManager

        val serializer =
            object : SystemInstallSerializer {
                override suspend fun awaitFreeAndMarkPending(
                    packageName: String,
                    timeoutMs: Long,
                ) = Unit

                override fun markCompleted(packageName: String) = Unit

                override fun onAppResumed() = Unit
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

        return AppsViewModel(
            appsRepository = appsRepo,
            installer = installer,
            downloader = downloader,
            installedAppsRepository = installedAppsRepo,
            updateTasks = updateTasks,
            syncInstalledAppsUseCase = SyncInstalledAppsUseCase(packageMonitor, installedAppsRepo, Platform.ANDROID, logger),
            logger = logger,
            shareManager = shareManager,
            tweaksRepository = tweaksRepo,
            downloadOrchestrator = orchestrator,
            externalImportRepository = externalImportRepo,
            systemInstallSerializer = serializer,
            reviewsRepository = reviewsRepo,
            appScope = appScope,
            derivationDispatcher = derivationDispatcher,
            listDeriver = listDeriver,
            progressCoalesceWindowMs = progressCoalesceWindowMs,
            packageMonitor = packageMonitor,
            systemInstallReconciler = reconciler,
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

    private fun sampleOrchestratedDownload(
        packageName: String,
        stage: DownloadStage,
        progress: Int?,
    ) = OrchestratedDownload(
        id = packageName,
        packageName = packageName,
        repoOwner = "acme",
        repoName = "app",
        displayAppName = "App",
        assetName = "app.apk",
        assetSize = 100L,
        downloadUrl = "https://example.invalid/app.apk",
        releaseTag = "v2.0.0",
        filePath = null,
        installPolicy = InstallPolicy.InstallWhileForeground,
        stage = stage,
        progressPercent = progress,
        errorMessage = null,
    )

    private fun sampleDomainApp(
        packageName: String,
        appName: String,
        repoId: Long,
        isUpdateAvailable: Boolean,
    ) = InstalledApp(
        packageName = packageName,
        repoId = repoId,
        repoName = appName.lowercase().replace(' ', '-'),
        repoOwner = "acme",
        repoOwnerAvatarUrl = "https://example.invalid/a.png",
        repoDescription = null,
        primaryLanguage = "Kotlin",
        repoUrl = "https://github.com/acme/$repoId",
        installedVersion = "1.0.0",
        installedAssetName = "app.apk",
        installedAssetUrl = "https://example.invalid/1.apk",
        latestVersion = if (isUpdateAvailable) "2.0.0" else "1.0.0",
        latestAssetName = "app.apk",
        latestAssetUrl = "https://example.invalid/2.apk",
        latestAssetSize = 100L,
        appName = appName,
        installSource = InstallSource.THIS_APP,
        installedAt = 1L,
        lastCheckedAt = System.currentTimeMillis(),
        lastUpdatedAt = 1L,
        isUpdateAvailable = isUpdateAvailable,
        signingFingerprint = null,
        systemArchitecture = "arm64-v8a",
        fileExtension = "apk",
    )

    private fun sampleAppItem(
        packageName: String,
        appName: String,
        repoId: Long,
        isUpdateAvailable: Boolean = false,
        isPendingInstall: Boolean = false,
        pendingInstallFilePath: String? = null,
    ) = AppItem(
        installedApp =
            InstalledAppUi(
                packageName = packageName,
                repoId = repoId,
                repoName = appName.lowercase().replace(' ', '-'),
                repoOwner = "acme",
                repoOwnerAvatarUrl = "https://example.invalid/a.png",
                repoDescription = null,
                primaryLanguage = "Kotlin",
                repoUrl = "https://github.com/acme/$repoId",
                installedVersion = "1.0.0",
                installedAssetName = "app.apk",
                installedAssetUrl = "https://example.invalid/1.apk",
                latestVersion = if (isUpdateAvailable) "2.0.0" else "1.0.0",
                latestAssetName = "app.apk",
                latestAssetUrl = "https://example.invalid/2.apk",
                latestAssetSize = 100L,
                appName = appName,
                installSource = InstallSource.THIS_APP,
                installedAt = 1L,
                lastCheckedAt = 1L,
                lastUpdatedAt = 1L,
                isUpdateAvailable = isUpdateAvailable,
                signingFingerprint = null,
                systemArchitecture = "arm64-v8a",
                fileExtension = "apk",
                isPendingInstall = isPendingInstall,
                pendingInstallFilePath = pendingInstallFilePath,
            ),
        updateState = UpdateState.Idle,
    )
}
