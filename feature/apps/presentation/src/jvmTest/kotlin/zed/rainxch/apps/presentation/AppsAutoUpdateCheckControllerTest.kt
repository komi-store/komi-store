package zed.rainxch.apps.presentation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskHandle
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.TaskStage
import zed.rainxch.core.domain.scheduling.UpdateSummary
import zed.rainxch.core.domain.scheduling.UpdateTasks
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppsAutoUpdateCheckControllerTest {
    private var now = 10_000_000L

    @Test
    fun disabledSwitchSkipsTheCheckUntilItIsTurnedOn() =
        runBlocking {
            val tasks = RecordingUpdateTasks()
            val switch = MutableStateFlow(false)
            val controller = controller(enabled = switch, tasks = tasks)
            assertFalse(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.FirstFrame))
            assertEquals(0, tasks.checkAllCalls)

            switch.value = true
            assertTrue(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.LibraryEntered))
            assertEquals(1, tasks.checkAllCalls)
        }

    @Test
    fun aLibraryVisitChecksAgainOnceTheLastCheckIsOldEnough() =
        runBlocking {
            val tasks = RecordingUpdateTasks()
            val controller = controller(enabled = flowOf(true), tasks = tasks)
            assertTrue(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.FirstFrame))

            now += AppsUpdateCheckPolicy.UPDATE_CHECK_COOLDOWN_MS - 1L
            assertFalse(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.LibraryEntered))

            now += 1L
            assertTrue(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.LibraryEntered))
            assertEquals(2, tasks.checkAllCalls)
        }

    @Test
    fun aNewInstallIsCheckedDuringTheCooldownAndOnlyThatOne() =
        runBlocking {
            val tasks = RecordingUpdateTasks()
            val apps = MutableStateFlow(listOf(app("org.old", lastCheckedAt = now)))
            val controller = controller(enabled = flowOf(true), tasks = tasks, apps = apps)
            assertFalse(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.LibraryEntered))

            now += AppsUpdateCheckPolicy.UPDATE_CHECK_COOLDOWN_MS
            assertTrue(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.LibraryEntered))
            val checked = app("org.old", lastCheckedAt = now)
            val waiting = app("org.waiting", lastCheckedAt = 0L).copy(isPendingInstall = true, installedVersion = "")
            apps.value = listOf(checked, waiting, app("org.new", lastCheckedAt = 0L))

            assertTrue(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.LibraryEntered))
            assertEquals(listOf("org.new"), tasks.checkedWindows)
            assertEquals(1, tasks.checkAllCalls)

            apps.value = listOf(checked)
            assertFalse(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.LibraryEntered))
            assertEquals(1, tasks.checkedWindows.size)
        }

    @Test
    fun aLinkedAppIsCheckedAloneAlsoAtTheFirstStart() =
        runBlocking {
            val tasks = RecordingUpdateTasks()
            val linked = app("org.linked", lastCheckedAt = 0L).copy(latestVersion = "v2.0.0")
            val apps = MutableStateFlow(listOf(app("org.old", lastCheckedAt = now), linked))
            val controller = controller(enabled = flowOf(true), tasks = tasks, apps = apps)

            assertTrue(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.FirstFrame))

            assertEquals(listOf("org.linked"), tasks.checkedWindows)
            assertEquals(0, tasks.checkAllCalls)
        }

    @Test
    fun aFailedCheckIsTriedAgainOnALaterLibraryVisit() =
        runBlocking {
            val tasks = RecordingUpdateTasks()
            tasks.outcome = TaskOutcome.Failed(TaskFailure(FailureCode.NetworkUnreachable))
            val controller = controller(enabled = flowOf(true), tasks = tasks)
            assertTrue(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.FirstFrame))
            assertEquals(null, controller.state.value.lastCheckedTimestamp)

            now += AppsUpdateCheckPolicy.AUTO_FAILURE_BACKOFF_MS
            assertTrue(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.LibraryEntered))
            assertEquals(2, tasks.checkAllCalls)
        }

    @Test
    fun firstTriggerRunsOneBackgroundCheckAndSettlesTimestamp() =
        runBlocking {
            val tasks = RecordingUpdateTasks()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val controller = controller(enabled = flowOf(true), tasks = tasks, scope = scope)
                assertTrue(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.FirstFrame))
                assertFalse(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.LibraryEntered))
                assertEquals(1, tasks.checkAllCalls)
                assertEquals(TaskDemand.NormalProgress, tasks.lastDemand)
                assertEquals(false, tasks.lastUserInitiated)
                assertEquals(now, controller.state.value.lastCheckedTimestamp)
                assertFalse(controller.state.value.isCheckingForUpdates)
                assertFalse(controller.runAutoCheckIfDue(AppsAutoUpdateCheckController.Trigger.LibraryEntered))
                assertEquals(1, tasks.checkAllCalls)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun constructionDoesNotResolveLazyDependencies() {
        var resolved = 0
        val tweaks =
            Proxy.newProxyInstance(
                TweaksRepository::class.java.classLoader,
                arrayOf(TweaksRepository::class.java),
            ) { _, _, _ -> null } as TweaksRepository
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
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            AppsAutoUpdateCheckController(
                appScope = scope,
                syncInstalledAppsUseCase = {
                    resolved += 1
                    error("sync dependency resolved during construction")
                },
                installedAppsRepository = {
                    resolved += 1
                    error("repository dependency resolved during construction")
                },
                tweaksRepository = tweaks,
                updateTasks = {
                    resolved += 1
                    error("update tasks resolved during construction")
                },
                logger = logger,
            )
            assertEquals(0, resolved)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun firstFrameRequestTriggersTheClaimedBackgroundCheck() =
        runBlocking {
            val tasks = RecordingUpdateTasks()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val controller = controller(enabled = flowOf(true), tasks = tasks, scope = scope)
                controller.onFirstFramePainted()
                withTimeout(5_000L) {
                    while (tasks.checkAllCalls < 1) delay(10L)
                }
                assertEquals(1, tasks.checkAllCalls)
                controller.onLibraryEntered()
                delay(50L)
                assertEquals(1, tasks.checkAllCalls)
            } finally {
                scope.cancel()
            }
        }

    private fun controller(
        enabled: Flow<Boolean>,
        tasks: RecordingUpdateTasks,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        apps: Flow<List<InstalledApp>> = flowOf(emptyList()),
    ): AppsAutoUpdateCheckController {
        val installedRepo =
            Proxy.newProxyInstance(
                InstalledAppsRepository::class.java.classLoader,
                arrayOf(InstalledAppsRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAllInstalledApps" -> apps
                    else -> null
                }
            } as InstalledAppsRepository
        val tweaks =
            Proxy.newProxyInstance(
                TweaksRepository::class.java.classLoader,
                arrayOf(TweaksRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getUpdateCheckEnabled" -> enabled
                    else -> null
                }
            } as TweaksRepository
        val monitor =
            object : PackageMonitor {
                override suspend fun isPackageInstalled(packageName: String): Boolean = false

                override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? = null

                override suspend fun getAllInstalledPackageNames(): Set<String> = emptySet()

                override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

                override fun canEnumerateInstalledPackages(): Boolean = false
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
        return AppsAutoUpdateCheckController(
            appScope = scope,
            syncInstalledAppsUseCase = { SyncInstalledAppsUseCase(monitor, installedRepo, Platform.ANDROID, logger) },
            installedAppsRepository = { installedRepo },
            tweaksRepository = tweaks,
            updateTasks = { tasks },
            logger = logger,
            nowMs = { now },
        )
    }

    private fun app(
        packageName: String,
        lastCheckedAt: Long,
    ) = InstalledApp(
        packageName = packageName,
        repoId = 1L,
        repoName = "app",
        repoOwner = "acme",
        repoOwnerAvatarUrl = "",
        repoDescription = null,
        primaryLanguage = null,
        repoUrl = "https://github.com/acme/app",
        installedVersion = "1.0.0",
        installedAssetName = null,
        installedAssetUrl = null,
        latestVersion = null,
        latestAssetName = null,
        latestAssetUrl = null,
        latestAssetSize = null,
        appName = "App",
        installSource = InstallSource.THIS_APP,
        installedAt = 1L,
        lastCheckedAt = lastCheckedAt,
        lastUpdatedAt = 1L,
        isUpdateAvailable = false,
        signingFingerprint = null,
        systemArchitecture = "arm64-v8a",
        fileExtension = "apk",
    )

    private class RecordingUpdateTasks : UpdateTasks {
        val checkedWindows = mutableListOf<String>()
        var checkAllCalls = 0
        var lastDemand: TaskDemand? = null
        var lastUserInitiated: Boolean? = null
        var outcome: TaskOutcome<UpdateSummary> = TaskOutcome.Completed(UpdateSummary(emptyList()))

        override suspend fun checkWindow(
            packageName: String,
            demand: TaskDemand,
            userInitiated: Boolean,
        ): TaskHandle<UpdateCheckResult> {
            checkedWindows += packageName
            return finishedHandle(TaskOutcome.Cancelled)
        }

        override suspend fun checkAll(
            demand: TaskDemand,
            userInitiated: Boolean,
        ): TaskHandle<UpdateSummary> {
            checkAllCalls += 1
            lastDemand = demand
            lastUserInitiated = userInitiated
            return finishedHandle(outcome)
        }

        private fun <T> finishedHandle(result: TaskOutcome<T>): TaskHandle<T> =
            object : TaskHandle<T> {
                override val stage = MutableStateFlow<TaskStage>(TaskStage.Terminal)

                override suspend fun await(): TaskOutcome<T> = result

                override fun detachWait() = Unit
            }

        override suspend fun cancelWindow(packageName: String) = Unit

        override suspend fun cancelAll() = Unit

        override suspend fun resetSoftState() = Unit
    }
}
