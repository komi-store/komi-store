package zed.rainxch.core.data.services

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import zed.rainxch.core.data.local.db.dao.ExternalLinkDao
import zed.rainxch.core.data.scheduling.shouldRetryUpdateCheck
import zed.rainxch.core.domain.diagnostics.DiagnosticEvent
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.InstallerType
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskHandle
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.TaskStage
import zed.rainxch.core.domain.scheduling.UpdateSummary
import zed.rainxch.core.domain.scheduling.UpdateTasks
import zed.rainxch.core.domain.system.DatabaseRecoverySource
import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.ScanResult
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Suppress("MagicNumber", "TooManyFunctions")
class UpdateCheckWorkerPhase2Test {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun cooldownActiveWithoutKnownUpdatesRequestsRetry() =
        runBlocking {
            val reporter = RecordingReporter()
            val outcome = TaskOutcome.Failed(TaskFailure(FailureCode.CooldownActive))
            startWorkerKoin(
                apps = emptyList(),
                tasks = FakeUpdateTasks(outcome),
                reporter = reporter,
            )

            val result = TestListenableWorkerBuilder<UpdateCheckWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Retry>(result)
            val event =
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .single { it.fallbackKind == "WorkerCooldownRetry" }
            assertEquals(DiagnosticSeverity.INFO, event.severity)
            assertEquals("update-check-worker", event.stage)
            Unit
        }

    @Test
    fun cooldownActiveWithKnownUpdateStillShowsTheSharedNotification() =
        runBlocking {
            val outcome = TaskOutcome.Failed(TaskFailure(FailureCode.CooldownActive))
            startWorkerKoin(
                apps = listOf(actionableApp("com.example.known")),
                tasks = FakeUpdateTasks(outcome),
            )

            val result = TestListenableWorkerBuilder<UpdateCheckWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            val notificationManager = context.getSystemService(NotificationManager::class.java)
            val notification = shadowOf(notificationManager).getNotification(UpdateNotificationHelper.NOTIFICATION_ID)
            assertTrue(notification != null, "known updates must still be reported after a cooldown failure")
        }

    @Test
    fun pendingOnlyRowsDoNotProduceUpdatesNotification() =
        runBlocking {
            val pending =
                actionableApp("com.example.pending").copy(
                    isPendingInstall = true,
                    pendingInstallFilePath = "/tmp/pending.apk",
                )
            startWorkerKoin(
                apps = listOf(pending),
                tasks = FakeUpdateTasks(TaskOutcome.Completed(UpdateSummary(emptyList()))),
            )

            val result = TestListenableWorkerBuilder<UpdateCheckWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            val notificationManager = context.getSystemService(NotificationManager::class.java)
            assertNull(shadowOf(notificationManager).getNotification(UpdateNotificationHelper.NOTIFICATION_ID))
        }

    @Test
    fun anUpdateFoundUnderTheOldSettingIsNotAnnounced() =
        runBlocking {
            startWorkerKoin(
                apps = listOf(actionableApp("com.example.unanswered").copy(lastCheckedAt = 0L)),
                tasks = FakeUpdateTasks(TaskOutcome.Completed(UpdateSummary(emptyList()))),
            )

            val result = TestListenableWorkerBuilder<UpdateCheckWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            val notificationManager = context.getSystemService(NotificationManager::class.java)
            assertNull(shadowOf(notificationManager).getNotification(UpdateNotificationHelper.NOTIFICATION_ID))
        }

    @Test
    fun cancellationFromThePeriodicDeltaScanIsRethrown() =
        runBlocking {
            val monitor = FakeMonitor(installedPackages = setOf("com.example.new"))
            val external =
                FakeExternalImport(
                    onDeltaScan = { throw CancellationException("worker cancelled") },
                )
            startWorkerKoin(
                apps = emptyList(),
                tasks = FakeUpdateTasks(TaskOutcome.Completed(UpdateSummary(emptyList()))),
                monitor = monitor,
                externalImport = external,
            )

            var propagated = false
            try {
                TestListenableWorkerBuilder<UpdateCheckWorker>(context).build().doWork()
            } catch (_: CancellationException) {
                propagated = true
            }

            assertTrue(propagated, "CancellationException from the delta scan must not be swallowed")
        }

    @Test
    fun queuedBudgetOnlyCountsContinuousQueuedTimeAndResetsOnRunning() =
        runBlocking {
            val handle = ManualHandle()
            val helper =
                async {
                    awaitUpdateCheckWithQueuedBudget(handle, queuedBudgetMs = 200L)
                }
            handle.stage.value = TaskStage.Running(0, 1)
            delay(260L)
            assertTrue(!helper.isCompleted, "Running time must not consume the queued budget")

            handle.stage.value = TaskStage.Queued(zed.rainxch.core.domain.scheduling.TaskWaitReason.WaitingCooldown)
            delay(120L)
            handle.stage.value = TaskStage.Running(1, 2)
            delay(80L)
            handle.stage.value = TaskStage.Queued(zed.rainxch.core.domain.scheduling.TaskWaitReason.WaitingCooldown)
            delay(120L)
            assertTrue(!helper.isCompleted, "A Running transition must reset the continuous queued timer")

            handle.complete(TaskOutcome.Completed(UpdateSummary(emptyList())))
            val outcome = withTimeout(2_000L) { helper.await() }
            assertEquals(0, handle.detachCount)
            assertIs<TaskOutcome.Completed<UpdateSummary>>(outcome)
            Unit
        }

    @Test
    fun queuedBudgetExpiryDetachesWithoutCancellingTheTask() =
        runBlocking {
            val reporter = RecordingReporter()
            val handle = ManualHandle(TaskStage.Queued(zed.rainxch.core.domain.scheduling.TaskWaitReason.WaitingCooldown))
            val outcome =
                awaitUpdateCheckWithQueuedBudget(
                    handle = handle,
                    queuedBudgetMs = 80L,
                    reporter = reporter,
                )

            assertNull(outcome)
            assertEquals(1, handle.detachCount)
            val event =
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .single { it.fallbackKind == "WorkerParkedDetach" }
            assertEquals(DiagnosticSeverity.WARN, event.severity)
            assertEquals("update-check-worker", event.stage)
        }

    @Test
    fun workerFlushesDiagnosticsBeforeReturning() =
        runBlocking {
            val reporter = RecordingReporter()
            startWorkerKoin(
                apps = emptyList(),
                tasks = FakeUpdateTasks(TaskOutcome.Completed(UpdateSummary(emptyList()))),
                reporter = reporter,
            )

            val result = TestListenableWorkerBuilder<UpdateCheckWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            assertTrue(reporter.flushCalls >= 1)
        }

    @Test
    fun failedCheckWithOnlyUnreachableFailuresIsStillRetried() {
        val summary =
            UpdateSummary(
                listOf(
                    failedCheck("com.example.a", FailureCode.NetworkUnreachable),
                    failedCheck("com.example.b", FailureCode.CooldownActive),
                ),
            )
        assertTrue(shouldRetryUpdateCheck(TaskOutcome.Completed(summary)))
    }

    @Test
    @Config(sdk = [34])
    fun defaultAutoUpdateSplitsOwnedAndUnownedWithoutSwallowingExternalNotifications() =
        runBlocking {
            val owned = actionableApp("com.example.owned").copy(appName = "OwnedApp")
            val external = actionableApp("com.example.external").copy(appName = "ExternalApp")
            val shadowPm = shadowOf(context.packageManager)
            shadowPm.setCanRequestPackageInstalls(true)
            shadowPm.setInstallSourceInfo(owned.packageName, context.packageName, context.packageName)
            // Even if initiatingPackageName matches self, installingPackageName is another store -> unowned.
            shadowPm.setInstallSourceInfo(external.packageName, context.packageName, "com.android.vending")

            startWorkerKoin(
                apps = listOf(owned, external),
                tasks = FakeUpdateTasks(TaskOutcome.Completed(UpdateSummary(emptyList()))),
                autoUpdateEnabled = true,
                installerType = InstallerType.DEFAULT,
            )

            val result = TestListenableWorkerBuilder<UpdateCheckWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            val notificationManager = context.getSystemService(NotificationManager::class.java)
            val notification = shadowOf(notificationManager).getNotification(UpdateNotificationHelper.NOTIFICATION_ID)
            assertTrue(notification != null, "unowned external updates must still trigger a user notification")
            val contentText = shadowOf(notification).contentText?.toString().orEmpty()
            val contentTitle = shadowOf(notification).contentTitle?.toString().orEmpty()
            val combined = "$contentTitle $contentText"
            assertTrue(combined.contains("ExternalApp"), "notification must report the external app; got: $combined")
            assertTrue(!combined.contains("OwnedApp"), "owned app is scheduled for auto-update, not mixed into unowned notify")

            val workInfos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(AutoUpdateWorker.WORK_NAME).get()
            assertTrue(workInfos.isNotEmpty(), "owned updates must schedule AutoUpdateWorker under DEFAULT installer")
        }

    @Test
    @Config(sdk = [34])
    fun anotherDefaultApkInstallerTurnsUnattendedUpdatesIntoANotification() =
        runBlocking {
            val owned = actionableApp("com.example.owned").copy(appName = "OwnedApp")
            val shadowPm = shadowOf(context.packageManager)
            shadowPm.setCanRequestPackageInstalls(true)
            shadowPm.setInstallSourceInfo(owned.packageName, context.packageName, context.packageName)
            assertTrue(context.ownsUnattendedUpdateFor(owned.packageName))
            installDefaultApkInstaller("com.example.installer")
            assertFalse(context.ownsUnattendedUpdateFor(owned.packageName))

            startWorkerKoin(
                apps = listOf(owned),
                tasks = FakeUpdateTasks(TaskOutcome.Completed(UpdateSummary(emptyList()))),
                autoUpdateEnabled = true,
                installerType = InstallerType.DEFAULT,
            )

            val result = TestListenableWorkerBuilder<UpdateCheckWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            val notificationManager = context.getSystemService(NotificationManager::class.java)
            assertTrue(shadowOf(notificationManager).getNotification(UpdateNotificationHelper.NOTIFICATION_ID) != null)
            val workInfos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(AutoUpdateWorker.WORK_NAME).get()
            assertTrue(workInfos.isEmpty(), "nothing may install past the installer the user chose")
        }

    @Test
    @Config(sdk = [34])
    fun installSessionsAreKeptWhileTheLibraryIsAStandIn() =
        runBlocking {
            val packageInstaller = context.packageManager.packageInstaller
            val sessionId =
                packageInstaller.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
            val tasks = FakeUpdateTasks(TaskOutcome.Completed(UpdateSummary(emptyList())))

            startWorkerKoin(apps = emptyList(), tasks = tasks, isTemporarySession = true)
            TestListenableWorkerBuilder<UpdateCheckWorker>(context).build().doWork()
            assertNotNull(packageInstaller.getSessionInfo(sessionId))

            startWorkerKoin(apps = emptyList(), tasks = tasks)
            TestListenableWorkerBuilder<UpdateCheckWorker>(context).build().doWork()
            assertNull(packageInstaller.getSessionInfo(sessionId))
        }

    private fun installDefaultApkInstaller(installerPackage: String) {
        val component = ComponentName(installerPackage, "$installerPackage.InstallActivity")
        val appInfo = ApplicationInfo().apply { packageName = installerPackage }
        val shadowPm = shadowOf(context.packageManager)
        shadowPm.installPackage(
            PackageInfo().apply {
                packageName = installerPackage
                applicationInfo = appInfo
            },
        )
        shadowPm.addOrUpdateActivity(
            ActivityInfo().apply {
                packageName = installerPackage
                name = component.className
                applicationInfo = appInfo
                exported = true
            },
        )
        shadowPm.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_VIEW, AndroidInstaller.APK_MIME_TYPE).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataScheme("content")
            },
        )
    }

    @Suppress("LongParameterList")
    private fun startWorkerKoin(
        apps: List<InstalledApp>,
        tasks: UpdateTasks,
        monitor: FakeMonitor = FakeMonitor(),
        externalImport: ExternalImportRepository = FakeExternalImport(),
        reporter: DiagnosticReporter? = null,
        autoUpdateEnabled: Boolean = false,
        installerType: InstallerType = InstallerType.DEFAULT,
        isTemporarySession: Boolean = false,
    ) {
        stopKoin()
        val repo = FakeInstalledAppsRepository(apps)
        val tweaks = FakeTweaksRepository(autoUpdateEnabled = autoUpdateEnabled, installerType = installerType)
        val linkDao = FakeExternalLinkDao()
        startKoin {
            modules(
                module {
                    single<InstalledAppsRepository> { repo }
                    single<UpdateTasks> { tasks }
                    single<SyncInstalledAppsUseCase> {
                        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, TestLogger)
                    }
                    single<TweaksRepository> { tweaks }
                    single<ExternalImportRepository> { externalImport }
                    single<ExternalLinkDao> { linkDao }
                    single<PackageMonitor> { monitor }
                    single<DatabaseRecoverySource> { FakeRecoverySource(isTemporarySession) }
                    if (reporter != null) single<DiagnosticReporter> { reporter }
                },
            )
        }
    }

    private class FakeRecoverySource(
        override val isTemporarySession: Boolean,
    ) : DatabaseRecoverySource by unsupported(DatabaseRecoverySource::class.java)

    private class RecordingReporter : DiagnosticReporter {
        val events = mutableListOf<DiagnosticEvent>()
        var flushCalls: Int = 0
            private set

        override fun report(event: DiagnosticEvent) {
            events += event
        }

        override suspend fun flush() {
            flushCalls += 1
        }
    }

    private class FakeUpdateTasks(
        private val outcome: TaskOutcome<UpdateSummary>,
    ) : UpdateTasks by unsupported(UpdateTasks::class.java) {
        override suspend fun checkAll(
            demand: zed.rainxch.core.domain.scheduling.TaskDemand,
            userInitiated: Boolean,
        ): TaskHandle<UpdateSummary> = ManualHandle().also { it.complete(outcome) }
    }

    private class ManualHandle(
        initialStage: TaskStage = TaskStage.Running(0, 1),
    ) : TaskHandle<UpdateSummary> {
        override val stage: MutableStateFlow<TaskStage> = MutableStateFlow(initialStage)
        private val outcome = CompletableDeferred<TaskOutcome<UpdateSummary>>()
        var detachCount: Int = 0
            private set

        fun complete(value: TaskOutcome<UpdateSummary>) {
            outcome.complete(value)
        }

        override suspend fun await(): TaskOutcome<UpdateSummary> = outcome.await()

        override fun detachWait() {
            detachCount += 1
        }
    }

    private class FakeInstalledAppsRepository(
        private val apps: List<InstalledApp>,
    ) : InstalledAppsRepository by unsupported(InstalledAppsRepository::class.java) {
        override fun getAppsWithUpdates(): Flow<List<InstalledApp>> = flowOf(apps)

        override fun getAllInstalledApps(): Flow<List<InstalledApp>> = flowOf(emptyList())
    }

    private class FakeTweaksRepository(
        private val autoUpdateEnabled: Boolean = false,
        private val installerType: InstallerType = InstallerType.DEFAULT,
    ) : TweaksRepository by unsupported(TweaksRepository::class.java) {
        override fun getAutoUpdateEnabled(): Flow<Boolean> = flowOf(autoUpdateEnabled)

        override fun getDefaultInstallerAutoUpdateEnabled(): Flow<Boolean> = flowOf(autoUpdateEnabled)

        override fun getAutoUpdateAllowMetered(): Flow<Boolean> = flowOf(true)

        override fun getInstallerType(): Flow<InstallerType> = flowOf(installerType)
    }

    private class FakeExternalLinkDao : ExternalLinkDao by unsupported(ExternalLinkDao::class.java) {
        override suspend fun getDoNotRescanPackageNames(): List<String> = emptyList()

        override suspend fun getActiveSkippedPackageNames(now: Long): List<String> = emptyList()
    }

    private class FakeMonitor(
        private val installedPackages: Set<String> = emptySet(),
    ) : PackageMonitor by unsupported(PackageMonitor::class.java) {
        override suspend fun getAllInstalledPackageNames(): Set<String> = installedPackages

        override fun canEnumerateInstalledPackages(): Boolean = false
    }

    private class FakeExternalImport(
        private val onDeltaScan: suspend (Set<String>) -> Unit = {},
    ) : ExternalImportRepository by unsupported(ExternalImportRepository::class.java) {
        override suspend fun runDeltaScan(changedPackageNames: Set<String>): ScanResult {
            onDeltaScan(changedPackageNames)
            return ScanResult(
                totalCandidates = 0,
                newCandidates = 0,
                autoLinked = 0,
                pendingReview = 0,
                durationMillis = 0,
                permissionGranted = true,
            )
        }
    }

    private object TestLogger : KomiStoreLogger {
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
}

private fun actionableApp(packageName: String): InstalledApp =
    InstalledApp(
        packageName = packageName,
        repoId = 1L,
        repoName = "repo",
        repoOwner = "owner",
        repoOwnerAvatarUrl = "",
        repoDescription = null,
        primaryLanguage = null,
        repoUrl = "https://github.com/owner/repo",
        installedVersion = "1.0.0",
        installedAssetName = "app-1.0.0.apk",
        installedAssetUrl = "https://example.invalid/app-1.0.0.apk",
        latestVersion = "2.0.0",
        latestAssetName = "app-2.0.0.apk",
        latestAssetUrl = "https://example.invalid/app-2.0.0.apk",
        latestAssetSize = 10L,
        appName = "App",
        installSource = zed.rainxch.core.domain.model.installation.InstallSource.MANUAL,
        installedAt = 1L,
        lastCheckedAt = 1L,
        lastUpdatedAt = 1L,
        isUpdateAvailable = true,
        signingFingerprint = null,
        systemArchitecture = "AARCH64",
        fileExtension = "apk",
    )

private fun failedCheck(
    packageName: String,
    code: FailureCode,
): zed.rainxch.core.domain.scheduling.PackageCheckResult =
    zed.rainxch.core.domain.scheduling.PackageCheckResult(
        packageName = packageName,
        outcome = TaskOutcome.Failed(TaskFailure(code)),
    )

private fun <T : Any> unsupported(interfaceType: Class<T>): T =
    requireNotNull(
        interfaceType.cast(
            Proxy.newProxyInstance(interfaceType.classLoader, arrayOf<Class<*>>(interfaceType)) { proxy, method, args ->
                when (method.name) {
                    "toString" -> "unsupported ${interfaceType.simpleName}"

                    "hashCode" -> System.identityHashCode(proxy)

                    "equals" -> proxy === args?.firstOrNull()

                    else -> throw UnsupportedOperationException(
                        "${interfaceType.simpleName}.${method.name} is outside this fixture",
                    )
                }
            },
        ),
    ) {
        "the proxy for ${interfaceType.name} must implement the interface it was created for"
    }
