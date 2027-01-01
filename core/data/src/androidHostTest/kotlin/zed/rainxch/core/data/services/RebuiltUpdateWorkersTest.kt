@file:Suppress("MagicNumber", "TooManyFunctions")

package zed.rainxch.core.data.services

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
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
import zed.rainxch.core.data.services.dhizuku.DhizukuServiceManager
import zed.rainxch.core.data.services.root.RootServiceManager
import zed.rainxch.core.data.services.shizuku.ShizukuServiceManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.InstallerType
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskHandle
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.TaskStage
import zed.rainxch.core.domain.scheduling.UpdateSummary
import zed.rainxch.core.domain.scheduling.UpdateTasks
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class RebuiltUpdateWorkersTest {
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
    fun updateCheckWorkerNotifiesRebuiltUpdatesOnSilentInstallerBranch() =
        runBlocking {
            val rebuilt = sampleUpdateApp("com.example.rebuilt", "RebuiltApp", UpdateReason.SAME_VERSION_REPUBLISHED)
            val normal = sampleUpdateApp("com.example.normal", "NormalApp", UpdateReason.VERSION_ADVANCED)
            startCheckWorkerKoin(
                apps = listOf(rebuilt, normal),
                autoUpdateEnabled = true,
                installerType = InstallerType.SHIZUKU,
            )

            val result = TestListenableWorkerBuilder<UpdateCheckWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            val nm = context.getSystemService(NotificationManager::class.java)
            val notification = shadowOf(nm).getNotification(UpdateNotificationHelper.NOTIFICATION_ID)
            assertNotNull(notification, "rebuilt update must still produce notification under silent installer")
            val text = "${shadowOf(notification).contentTitle} ${shadowOf(notification).contentText}"
            assertTrue(text.contains("RebuiltApp"), "expected RebuiltApp in notification, got: $text")
            assertTrue(!text.contains("NormalApp"), "normal update goes to AutoUpdateWorker, not notification")
            val workInfos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(AutoUpdateWorker.WORK_NAME).get()
            assertTrue(workInfos.isNotEmpty(), "non-rebuilt update must still schedule AutoUpdateWorker")
        }

    @Test
    @Suppress("DEPRECATION")
    fun updateCheckWorkerAnnouncesAutoUpdatesThatHaveToWaitForWifi() =
        runBlocking {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            shadowOf(connectivity).setActiveNetworkInfo(connectivity.getNetworkInfo(ConnectivityManager.TYPE_MOBILE))
            startCheckWorkerKoin(
                apps = listOf(sampleUpdateApp("com.example.normal", "NormalApp", UpdateReason.VERSION_ADVANCED)),
                autoUpdateEnabled = true,
                installerType = InstallerType.SHIZUKU,
                allowMetered = false,
            )

            val result = TestListenableWorkerBuilder<UpdateCheckWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            val nm = context.getSystemService(NotificationManager::class.java)
            val notification = shadowOf(nm).getNotification(UpdateNotificationHelper.NOTIFICATION_ID)
            assertNotNull(notification, "an update that waits for Wi-Fi must be announced")
            assertTrue(shadowOf(notification).contentTitle.contains("NormalApp"))
            val workInfos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(AutoUpdateWorker.WORK_NAME).get()
            assertTrue(workInfos.isNotEmpty(), "the automatic update stays queued for Wi-Fi")
        }

    @Test
    @Config(sdk = [34])
    fun updateCheckWorkerNotifiesOwnedRebuiltUpdatesOnDefaultInstallerBranch() =
        runBlocking {
            val ownedRebuilt = sampleUpdateApp("com.example.ownedrebuilt", "OwnedRebuilt", UpdateReason.SAME_VERSION_REPUBLISHED)
            val ownedNormal = sampleUpdateApp("com.example.ownednormal", "OwnedNormal", UpdateReason.VERSION_ADVANCED)
            val shadowPm = shadowOf(context.packageManager)
            shadowPm.setCanRequestPackageInstalls(true)
            shadowPm.setInstallSourceInfo(ownedRebuilt.packageName, context.packageName, context.packageName)
            shadowPm.setInstallSourceInfo(ownedNormal.packageName, context.packageName, context.packageName)

            startCheckWorkerKoin(
                apps = listOf(ownedRebuilt, ownedNormal),
                autoUpdateEnabled = true,
                installerType = InstallerType.DEFAULT,
            )

            val result = TestListenableWorkerBuilder<UpdateCheckWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            val nm = context.getSystemService(NotificationManager::class.java)
            val notification = shadowOf(nm).getNotification(UpdateNotificationHelper.NOTIFICATION_ID)
            assertNotNull(notification, "owned rebuilt update must notify instead of being dropped")
            val text = "${shadowOf(notification).contentTitle} ${shadowOf(notification).contentText}"
            assertTrue(text.contains("OwnedRebuilt"), "expected OwnedRebuilt in notification, got: $text")
            assertTrue(!text.contains("OwnedNormal"), "owned normal update must go to AutoUpdateWorker")
            val workInfos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(AutoUpdateWorker.WORK_NAME).get()
            assertTrue(workInfos.isNotEmpty())
        }

    @Test
    fun autoUpdateWorkerSkipsRebuiltUpdatesCompletely() =
        runBlocking {
            context
                .getSharedPreferences("komi_root_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("root_granted_before", true)
                .commit()

            val rebuiltOnly = sampleUpdateApp("com.example.rebuilt", "RebuiltApp", UpdateReason.SAME_VERSION_REPUBLISHED)
            var downloadCalls = 0
            val downloader =
                object : Downloader by workerUnsupported(Downloader::class.java) {
                    override suspend fun getDownloadedFilePath(fileName: String): String? {
                        downloadCalls += 1
                        return null
                    }
                }

            startAutoUpdateKoin(listOf(rebuiltOnly), InstallerType.ROOT, downloader)

            val result = TestListenableWorkerBuilder<AutoUpdateWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            assertEquals(0, downloadCalls, "AutoUpdateWorker must skip rebuilt updates")
        }

    @Test
    @Config(sdk = [34])
    fun autoUpdateWorkerKeepsRebuiltUpdatesInTheNoticeItReplaces() =
        runBlocking {
            shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
            val rebuilt = sampleUpdateApp("com.example.rebuilt", "RebuiltApp", UpdateReason.SAME_VERSION_REPUBLISHED)
            val unowned = sampleUpdateApp("com.example.unowned", "UnownedApp", UpdateReason.VERSION_ADVANCED)
            startAutoUpdateKoin(listOf(rebuilt, unowned), InstallerType.DEFAULT, workerUnsupported(Downloader::class.java))

            val result = TestListenableWorkerBuilder<AutoUpdateWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            val nm = context.getSystemService(NotificationManager::class.java)
            val notification = shadowOf(nm).getNotification(UpdateNotificationHelper.NOTIFICATION_ID)
            assertNotNull(notification)
            assertEquals("UnownedApp, RebuiltApp", shadowOf(notification).contentText.toString())
        }

    @Test
    @Config(sdk = [34])
    fun autoUpdateWorkerLooksChangedSettingsUpFirstAndSkipsTheUnansweredOnes() =
        runBlocking {
            shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
            val answered = sampleUpdateApp("com.example.answered", "AnsweredApp", UpdateReason.VERSION_ADVANCED)
            val unanswered = sampleUpdateApp("com.example.unanswered", "SilentApp", UpdateReason.VERSION_ADVANCED)
            startAutoUpdateKoin(
                apps = listOf(answered, unanswered).map { it.copy(lastCheckedAt = 0L) },
                installerType = InstallerType.DEFAULT,
                downloader = workerUnsupported(Downloader::class.java),
                answering = setOf(answered.packageName),
            )

            val result = TestListenableWorkerBuilder<AutoUpdateWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            val nm = context.getSystemService(NotificationManager::class.java)
            val notification = shadowOf(nm).getNotification(UpdateNotificationHelper.NOTIFICATION_ID)
            assertNotNull(notification)
            val text = "${shadowOf(notification).contentTitle} ${shadowOf(notification).contentText}"
            assertTrue(text.contains("AnsweredApp"), "the update that was looked up again is announced, got: $text")
            assertTrue(!text.contains("SilentApp"), "an update of the old setting is not announced, got: $text")
        }

    private fun startAutoUpdateKoin(
        apps: List<InstalledApp>,
        installerType: InstallerType,
        downloader: Downloader,
        answering: Set<String> = emptySet(),
    ) {
        stopKoin()
        startKoin {
            modules(
                module {
                    single<InstalledAppsRepository> { SimpleAppsRepo(apps, answering) }
                    single<Installer> { workerUnsupported(Installer::class.java) }
                    single<Downloader> { downloader }
                    single<DigestVerifier> { workerUnsupported(DigestVerifier::class.java) }
                    single<TweaksRepository> { SimpleTweaksRepo(autoUpdateEnabled = true, installerType = installerType) }
                    single { ShizukuServiceManager(context) }
                    single { DhizukuServiceManager(context) }
                    single { RootServiceManager(context, CoroutineScope(SupervisorJob() + Dispatchers.IO)) }
                    single<SystemInstallSerializer> { DefaultSystemInstallSerializer() }
                },
            )
        }
    }

    private fun startCheckWorkerKoin(
        apps: List<InstalledApp>,
        autoUpdateEnabled: Boolean,
        installerType: InstallerType,
        allowMetered: Boolean = true,
    ) {
        stopKoin()
        val repo = SimpleAppsRepo(apps)
        val tweaks = SimpleTweaksRepo(autoUpdateEnabled, installerType, allowMetered)
        val monitor = SimpleMonitor()
        val tasks = SimpleUpdateTasks()
        startKoin {
            modules(
                module {
                    single<InstalledAppsRepository> { repo }
                    single<UpdateTasks> { tasks }
                    single<SyncInstalledAppsUseCase> {
                        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, QuietLogger)
                    }
                    single<TweaksRepository> { tweaks }
                    single<ExternalImportRepository> { workerUnsupported(ExternalImportRepository::class.java) }
                    single<ExternalLinkDao> { workerUnsupported(ExternalLinkDao::class.java) }
                    single<PackageMonitor> { monitor }
                },
            )
        }
    }

    private fun sampleUpdateApp(
        pkg: String,
        name: String,
        reason: UpdateReason,
    ): InstalledApp =
        InstalledApp(
            packageName = pkg,
            repoId = 1L,
            repoName = "repo",
            repoOwner = "owner",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://github.com/owner/repo",
            installedVersion = "1.0.0",
            installedAssetName = "app.apk",
            installedAssetUrl = "https://example.invalid/app.apk",
            latestVersion = if (reason == UpdateReason.SAME_VERSION_REPUBLISHED) "1.0.0" else "2.0.0",
            latestAssetName = "app-new.apk",
            latestAssetUrl = "https://example.invalid/app-new.apk",
            latestAssetSize = 10_000L,
            appName = name,
            installSource = InstallSource.MANUAL,
            installedAt = 1L,
            lastCheckedAt = 1L,
            lastUpdatedAt = 1L,
            isUpdateAvailable = true,
            signingFingerprint = null,
            systemArchitecture = "AARCH64",
            fileExtension = "apk",
            updateReason = reason,
        )

    private class SimpleAppsRepo(
        private var apps: List<InstalledApp>,
        private val answering: Set<String> = emptySet(),
    ) : InstalledAppsRepository by workerUnsupported(InstalledAppsRepository::class.java) {
        override fun getAppsWithUpdates(): Flow<List<InstalledApp>> = flowOf(apps)

        override suspend fun checkForUpdates(
            packageName: String,
            demand: TaskDemand?,
            userInitiated: Boolean,
        ): Boolean {
            if (packageName in answering) {
                apps = apps.map { if (it.packageName == packageName) it.copy(lastCheckedAt = 1L) else it }
            }
            return true
        }

        override fun getAllInstalledApps(): Flow<List<InstalledApp>> = flowOf(emptyList())
    }

    private class SimpleTweaksRepo(
        private val autoUpdateEnabled: Boolean,
        private val installerType: InstallerType,
        private val allowMetered: Boolean = true,
    ) : TweaksRepository by workerUnsupported(TweaksRepository::class.java) {
        override fun getAutoUpdateEnabled(): Flow<Boolean> = flowOf(autoUpdateEnabled)

        override fun getDefaultInstallerAutoUpdateEnabled(): Flow<Boolean> = flowOf(autoUpdateEnabled)

        override fun getAutoUpdateAllowMetered(): Flow<Boolean> = flowOf(allowMetered)

        override fun getInstallerType(): Flow<InstallerType> = flowOf(installerType)
    }

    private class SimpleMonitor : PackageMonitor by workerUnsupported(PackageMonitor::class.java) {
        override fun canEnumerateInstalledPackages(): Boolean = false

        override suspend fun getAllInstalledPackageNames(): Set<String> = emptySet()
    }

    private class SimpleUpdateTasks : UpdateTasks by workerUnsupported(UpdateTasks::class.java) {
        override suspend fun checkAll(
            demand: TaskDemand,
            userInitiated: Boolean,
        ): TaskHandle<UpdateSummary> =
            object : TaskHandle<UpdateSummary> {
                override val stage = MutableStateFlow<TaskStage>(TaskStage.Running(0, 1))
                private val done = CompletableDeferred<TaskOutcome<UpdateSummary>>(TaskOutcome.Completed(UpdateSummary(emptyList())))

                override suspend fun await(): TaskOutcome<UpdateSummary> = done.await()

                override fun detachWait() = Unit
            }
    }

    private object QuietLogger : KomiStoreLogger {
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

private fun <T : Any> workerUnsupported(interfaceType: Class<T>): T =
    requireNotNull(
        interfaceType.cast(
            Proxy.newProxyInstance(interfaceType.classLoader, arrayOf<Class<*>>(interfaceType)) { proxy, method, args ->
                when (method.name) {
                    "toString" -> "unsupported ${interfaceType.simpleName}"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> throw UnsupportedOperationException("${interfaceType.simpleName}.${method.name} not stubbed")
                }
            },
        ),
    )
