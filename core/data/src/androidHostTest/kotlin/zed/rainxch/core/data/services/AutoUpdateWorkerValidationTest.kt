package zed.rainxch.core.data.services

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import zed.rainxch.core.data.download.AssetSourceGoneException
import zed.rainxch.core.data.download.AssetSourceRefetcher
import zed.rainxch.core.data.download.FilesInUse
import zed.rainxch.core.data.network.StreamDigestVerifier
import zed.rainxch.core.data.services.root.RootServiceManager
import zed.rainxch.core.domain.diagnostics.DiagnosticEvent
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.InstallerType
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import zed.rainxch.core.domain.system.PendingInstallNotice
import zed.rainxch.core.domain.system.PendingInstallNotifier
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.update.UpdateAdvisory
import zed.rainxch.core.domain.utils.AssetFileName
import java.io.File
import java.lang.reflect.Proxy
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Suppress("MagicNumber", "TooManyFunctions")
class AutoUpdateWorkerValidationTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private lateinit var installer: RecordingInstaller
    private lateinit var downloader: CorruptedDownloader
    private lateinit var rootServiceManager: RootServiceManager

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)

        // A persisted prior grant is the state RootServiceManager trusts without opening a shell.
        context
            .getSharedPreferences(ROOT_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(ROOT_GRANTED_BEFORE, true)
            .commit()

        val trackedApp = installedApp(declaredDigest)
        installer =
            RecordingInstaller(
                ApkPackageInfo(
                    packageName = PACKAGE_NAME,
                    versionName = LATEST_VERSION,
                    versionCode = 2L,
                    appName = APP_NAME,
                    signingFingerprint = SIGNING_FINGERPRINT,
                ),
            )
        downloader =
            CorruptedDownloader(
                payload = CORRUPTED_BYTES.toByteArray(),
                deliveredFile = File(context.cacheDir, ASSET_NAME),
            )
        rootServiceManager = RootServiceManager(context, CoroutineScope(SupervisorJob() + Dispatchers.IO))

        startKoin {
            modules(
                module {
                    single<InstalledAppsRepository> { RecordingInstalledAppsRepository(trackedApp) }
                    single<Installer> { installer }
                    single<Downloader> { downloader }
                    single<DigestVerifier> { StreamDigestVerifier }
                    single<TweaksRepository> { StaticTweaksRepository(InstallerType.ROOT) }
                    single<SystemInstallSerializer> { NoOpSystemInstallSerializer }
                    single { rootServiceManager }
                },
            )
        }
    }

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun autoUpdateMustNotInstallBytesThatDoNotMatchTheDeclaredAssetDigest() =
        runBlocking {
            val worker = TestListenableWorkerBuilder<AutoUpdateWorker>(context).build()

            val result = worker.doWork()

            assertTrue(
                downloader.downloadAttempted,
                "AutoUpdateWorker never reached the download boundary; result=$result",
            )
            assertEquals(
                emptyList<InstallCall>(),
                installer.installs,
                "AutoUpdateWorker handed ${downloader.deliveredPath} (sha256=$corruptedDigest) to " +
                    "installer.install even though latestAssetDigest is $declaredDigest; " +
                    "identity=${downloader.receivedIdentity}, result=$result",
            )
            assertEquals(
                declaredDigest,
                downloader.receivedIdentity?.digest,
                "AutoUpdateWorker must hand the downloader the declared asset digest; " +
                    "got identity=${downloader.receivedIdentity}",
            )
        }

    @Test
    fun autoUpdateWithoutDeclaredDigestDownloadsIntoTheSameScopedNameInsteadOfReusingAnOldFile() =
        runBlocking {
            stopKoin()
            val scopedName = AssetFileName.scoped("sample-owner", "sample", ASSET_NAME)
            val delivered = File(context.cacheDir, scopedName)
            delivered.writeBytes(CORRUPTED_BYTES.toByteArray())
            val freshDownloader =
                CorruptedDownloader(
                    payload = RELEASE_BYTES.toByteArray(),
                    deliveredFile = delivered,
                )
            val untrackedDigestApp = installedApp(digest = null)
            val recordingRepository = RecordingInstalledAppsRepository(untrackedDigestApp)
            startKoin {
                modules(
                    module {
                        single<InstalledAppsRepository> { recordingRepository }
                        single<Installer> { installer }
                        single<Downloader> { freshDownloader }
                        single<DigestVerifier> { StreamDigestVerifier }
                        single<TweaksRepository> { StaticTweaksRepository(InstallerType.ROOT) }
                        single<SystemInstallSerializer> { NoOpSystemInstallSerializer }
                        single { rootServiceManager }
                    },
                )
            }

            val worker = TestListenableWorkerBuilder<AutoUpdateWorker>(context).build()
            worker.doWork()

            assertTrue(freshDownloader.downloadAttempted, "digest-less upgrade must still download")
            assertNull(freshDownloader.receivedIdentity?.digest)
            assertEquals(scopedName, freshDownloader.receivedSuggestedFileName)
            assertEquals(1, installer.installs.size, "the freshly downloaded bytes must be installed")
            assertEquals(delivered.absolutePath, installer.installs.single().filePath)
            assertTrue(delivered.readBytes().contentEquals(RELEASE_BYTES.toByteArray()))
            val staged = recordingRepository.stagedInstalls.single()
            assertEquals(delivered.absolutePath, staged.path)
            assertEquals(ASSET_NAME, staged.assetName)
            assertEquals(LATEST_VERSION, staged.version)
            assertEquals(recordingRepository.lastUpdatedApp?.latestAssetUrl, "https://example.invalid/$ASSET_NAME")
            assertTrue(recordingRepository.lastUpdatedApp?.isPendingInstall == true)
            assertTrue(recordingRepository.lastUpdatedApp?.pendingInstallStartedAt != null)
        }

    @Test
    fun theUpdateFileCountsAsInUseWhileTheWorkerChecksIt() =
        runBlocking {
            stopKoin()
            val scopedName = AssetFileName.scoped("sample-owner", "sample", ASSET_NAME)
            val filesInUse = FilesInUse(KSafe(context = context, fileName = "files_in_use_${System.nanoTime()}"))
            var namesDuringCheck = emptySet<String>()
            val verifier =
                object : DigestVerifier by StreamDigestVerifier {
                    override suspend fun verify(
                        filePath: String,
                        expectedDigest: String,
                    ): String? {
                        namesDuringCheck = filesInUse.names()
                        return StreamDigestVerifier.verify(filePath, expectedDigest)
                    }
                }
            startAutoUpdateKoin(
                repo = RecordingInstalledAppsRepository(installedApp(declaredDigest)),
                root = rootServiceManager,
                downloaderOverride =
                    CorruptedDownloader(
                        payload = RELEASE_BYTES.toByteArray(),
                        deliveredFile = File(context.cacheDir, scopedName),
                    ),
                digestVerifier = verifier,
                filesInUse = filesInUse,
            )

            val _ = TestListenableWorkerBuilder<AutoUpdateWorker>(context).build().doWork()

            assertEquals(setOf(scopedName), namesDuringCheck)
            assertEquals(1, installer.installs.size)
            assertTrue(filesInUse.names().isEmpty(), "the name must be let go once the row holds the file")
        }

    @Test
    fun pendingInstallRowsAreNotProcessedByAutoUpdateWorker() =
        runBlocking {
            stopKoin()
            val pending =
                installedApp(declaredDigest).copy(
                    isPendingInstall = true,
                    pendingInstallFilePath = "/tmp/pending.apk",
                    pendingInstallStartedAt = 1L,
                )
            val repo = RecordingInstalledAppsRepository(pending)
            startAutoUpdateKoin(repo, rootServiceManager)

            val result = TestListenableWorkerBuilder<AutoUpdateWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            assertTrue(!downloader.downloadAttempted)
            assertTrue(repo.stagedInstalls.isEmpty())
            assertTrue(installer.installs.isEmpty())
        }

    @Test
    fun delayedRootReadyIsAwaitedBeforeRunningTheInstall() =
        runBlocking {
            stopKoin()
            val delayedRoot =
                object : RootServiceManager(context, CoroutineScope(SupervisorJob() + Dispatchers.IO)) {
                    override suspend fun awaitReady(timeoutMs: Long): Boolean {
                        delay(100L)
                        return true
                    }
                }
            val repo = RecordingInstalledAppsRepository(installedApp(declaredDigest))
            val goodDownloader =
                CorruptedDownloader(
                    payload = RELEASE_BYTES.toByteArray(),
                    deliveredFile =
                        File(
                            context.cacheDir,
                            AssetFileName.scoped("sample-owner", "sample", ASSET_NAME),
                        ),
                )
            startAutoUpdateKoin(repo, delayedRoot, downloaderOverride = goodDownloader)

            TestListenableWorkerBuilder<AutoUpdateWorker>(context).build().doWork()

            assertEquals(1, installer.installs.size, "AutoUpdateWorker must wait for a delayed READY backend")
            assertEquals(1, repo.stagedInstalls.size)
        }

    @Test
    fun silentBackendTimeoutFallsBackToTheSharedUpdatesNotification() =
        runBlocking {
            stopKoin()
            shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val reporter = TestDiagnosticReporter()
            val unavailableRoot =
                object : RootServiceManager(context, CoroutineScope(SupervisorJob() + Dispatchers.IO)) {
                    override suspend fun awaitReady(timeoutMs: Long): Boolean = false
                }
            val repo = RecordingInstalledAppsRepository(installedApp(declaredDigest))
            startAutoUpdateKoin(repo, unavailableRoot, reporter = reporter)

            val result = TestListenableWorkerBuilder<AutoUpdateWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            assertTrue(installer.installs.isEmpty())
            val notificationManager = context.getSystemService(NotificationManager::class.java)
            assertTrue(
                shadowOf(notificationManager).getNotification(UpdateNotificationHelper.NOTIFICATION_ID) != null,
                "silent backend fallback must use the shared id 1001 update notification",
            )
            val event =
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .single { it.fallbackKind == "SilentBackendFallbackNotify" }
            assertEquals(DiagnosticSeverity.WARN, event.severity)
            assertEquals("auto-update-worker", event.stage)
            assertEquals(
                UpdateNotificationHelper.NOTIFICATION_ID.toString(),
                event.extraData["notificationId"],
            )
            assertTrue(reporter.flushCalls >= 1)
        }

    @Test
    fun refetchedIdentityIsWrittenToPendingAndLatestSnapshot() =
        runBlocking {
            stopKoin()
            val newUrl = "https://example.invalid/refetched/$ASSET_NAME"
            val newDigest = declaredDigest
            val refetcher =
                object : AssetSourceRefetcher {
                    override suspend fun refetch(spec: DownloadSpec): DownloadSpec =
                        spec.copy(
                            asset =
                                GithubAsset(
                                    id = 999L,
                                    name = ASSET_NAME,
                                    contentType = "application/vnd.android.package-archive",
                                    size = RELEASE_BYTES.length.toLong(),
                                    downloadUrl = newUrl,
                                    digest = newDigest,
                                ),
                            releaseTag = "2.1.0",
                            releaseId = 777L,
                        )
                }
            val delivered = File(context.cacheDir, AssetFileName.scoped("sample-owner", "sample", ASSET_NAME))
            val refetchingDownloader =
                RefetchingDownloader(
                    payload = RELEASE_BYTES.toByteArray(),
                    deliveredFile = delivered,
                )
            val initialApp =
                installedApp(
                    digest = "sha256:bea30cd896c8e18c5976aa81486673b0dfa608448ca7e2096d6adc1685c7c820",
                ).copy(latestReleaseId = 100L)
            val repo = RecordingInstalledAppsRepository(initialApp)
            startAutoUpdateKoin(
                repo = repo,
                root = rootServiceManager,
                downloaderOverride = refetchingDownloader,
                refetcher = refetcher,
            )

            TestListenableWorkerBuilder<AutoUpdateWorker>(context).build().doWork()

            assertEquals(1, installer.installs.size)
            val staged = repo.stagedInstalls.single()
            assertEquals(delivered.absolutePath, staged.path)
            assertEquals("2.1.0", staged.version)
            assertEquals(ASSET_NAME, staged.assetName)
            assertEquals(777L, staged.releaseId)
            assertEquals(999L, staged.assetId)
            assertEquals(newDigest, staged.assetDigest)
            val latest = repo.lastUpdatedApp
            assertEquals("2.1.0", latest?.latestVersion)
            assertEquals(newUrl, latest?.latestAssetUrl)
            assertEquals(777L, latest?.latestReleaseId)
            assertEquals(999L, latest?.latestAssetId)
            assertEquals(newDigest, latest?.latestAssetDigest)
        }

    @Test
    fun downloadedApkWithLowerVersionCodeIsBlockedAndMarkedDowngradeRequired() =
        runBlocking {
            stopKoin()
            val delivered = File(context.cacheDir, AssetFileName.scoped("sample-owner", "sample", ASSET_NAME))
            val downgradeDownloader =
                CorruptedDownloader(
                    payload = RELEASE_BYTES.toByteArray(),
                    deliveredFile = delivered,
                )
            installer =
                RecordingInstaller(
                    ApkPackageInfo(
                        packageName = PACKAGE_NAME,
                        versionName = LATEST_VERSION,
                        versionCode = 1L,
                        appName = APP_NAME,
                        signingFingerprint = SIGNING_FINGERPRINT,
                    ),
                )
            val appHigherLocalCode = installedApp(declaredDigest).copy(installedVersionCode = 5L)
            val repo = RecordingInstalledAppsRepository(appHigherLocalCode)
            startAutoUpdateKoin(repo, rootServiceManager, downloaderOverride = downgradeDownloader)

            val result = TestListenableWorkerBuilder<AutoUpdateWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            assertTrue(installer.installs.isEmpty(), "downgrade APK must not be handed to installer")
            assertTrue(repo.stagedInstalls.isEmpty(), "downgrade APK must not be staged")
            assertFalse(delivered.exists(), "downgrade APK temp file must be deleted")
            val updated = repo.lastUpdatedApp
            assertEquals(false, updated?.isUpdateAvailable)
            assertEquals(UpdateAdvisory.DOWNGRADE_REQUIRED, updated?.advisory)
        }

    @Test
    @Config(sdk = [34])
    fun defaultAutoUpdateOnlyInstallsOwnedAppsAndReleasesSerializerOnCompleted() =
        runBlocking {
            stopKoin()
            val owned = installedApp(declaredDigest)
            val external =
                installedApp(declaredDigest).copy(
                    packageName = "com.example.external.unowned",
                    appName = "External",
                )
            val shadowPm = shadowOf(context.packageManager)
            shadowPm.setCanRequestPackageInstalls(true)
            shadowPm.setInstallSourceInfo(owned.packageName, context.packageName, context.packageName)
            shadowPm.setInstallSourceInfo(external.packageName, context.packageName, "com.android.vending")

            val delivered = File(context.cacheDir, AssetFileName.scoped("sample-owner", "sample", ASSET_NAME))
            val goodDownloader =
                CorruptedDownloader(
                    payload = RELEASE_BYTES.toByteArray(),
                    deliveredFile = delivered,
                )
            val serializer = RecordingSystemInstallSerializer()
            val repo = RecordingInstalledAppsRepository(listOf(owned, external))
            startAutoUpdateKoin(
                repo = repo,
                root = rootServiceManager,
                downloaderOverride = goodDownloader,
                installerType = InstallerType.DEFAULT,
                serializer = serializer,
            )

            val result = TestListenableWorkerBuilder<AutoUpdateWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            assertEquals(1, installer.installs.size, "only store-owned app may run unattended default auto-update")
            assertEquals(false, installer.installs.single().allowUserActionPrompt)
            assertEquals(listOf(owned.packageName), serializer.completedPackages)
        }

    @Test
    @Config(sdk = [34])
    fun backgroundUserActionRequiredReleasesLockKeepsPendingApkAndNotifiesUser() =
        runBlocking {
            stopKoin()
            shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val owned = installedApp(declaredDigest)
            val shadowPm = shadowOf(context.packageManager)
            shadowPm.setCanRequestPackageInstalls(true)
            shadowPm.setInstallSourceInfo(owned.packageName, context.packageName, context.packageName)

            val delivered = File(context.cacheDir, AssetFileName.scoped("sample-owner", "sample", ASSET_NAME))
            val goodDownloader =
                CorruptedDownloader(
                    payload = RELEASE_BYTES.toByteArray(),
                    deliveredFile = delivered,
                )
            installer =
                RecordingInstaller(
                    apkInfo =
                        ApkPackageInfo(
                            packageName = PACKAGE_NAME,
                            versionName = LATEST_VERSION,
                            versionCode = 2L,
                            appName = APP_NAME,
                            signingFingerprint = SIGNING_FINGERPRINT,
                        ),
                    outcome = InstallOutcome.USER_ACTION_REQUIRED,
                )
            val serializer = RecordingSystemInstallSerializer()
            val pendingNotifier = RecordingPendingInstallNotifier()
            val repo = RecordingInstalledAppsRepository(listOf(owned))
            startAutoUpdateKoin(
                repo = repo,
                root = rootServiceManager,
                downloaderOverride = goodDownloader,
                installerType = InstallerType.DEFAULT,
                serializer = serializer,
                pendingNotifier = pendingNotifier,
            )

            val result = TestListenableWorkerBuilder<AutoUpdateWorker>(context).build().doWork()

            assertIs<ListenableWorker.Result.Success>(result)
            assertEquals(listOf(PACKAGE_NAME), serializer.completedPackages, "serializer lock must be released symmetrically")
            assertTrue(repo.pendingStatusClears.isEmpty(), "staged pending install must stay pending for user confirmation")
            assertTrue(delivered.exists(), "staged APK file must be kept on disk")
            assertEquals(listOf(PACKAGE_NAME), pendingNotifier.notifiedPackages)
            val notificationManager = context.getSystemService(NotificationManager::class.java)
            assertNull(
                shadowOf(notificationManager).getNotification(1005),
                "USER_ACTION_REQUIRED must not be misreported as a completed update summary",
            )
        }

    @Suppress("LongParameterList")
    private fun startAutoUpdateKoin(
        repo: RecordingInstalledAppsRepository,
        root: RootServiceManager,
        downloaderOverride: Downloader? = null,
        refetcher: AssetSourceRefetcher? = null,
        reporter: DiagnosticReporter? = null,
        installerType: InstallerType = InstallerType.ROOT,
        serializer: SystemInstallSerializer = NoOpSystemInstallSerializer,
        pendingNotifier: PendingInstallNotifier? = null,
        digestVerifier: DigestVerifier = StreamDigestVerifier,
        filesInUse: FilesInUse? = null,
    ) {
        stopKoin()
        startKoin {
            modules(
                module {
                    single<InstalledAppsRepository> { repo }
                    single<Installer> { installer }
                    single<Downloader> { downloaderOverride ?: downloader }
                    single<DigestVerifier> { digestVerifier }
                    single<TweaksRepository> { StaticTweaksRepository(installerType) }
                    single<SystemInstallSerializer> { serializer }
                    single<RootServiceManager> { root }
                    if (refetcher != null) single<AssetSourceRefetcher> { refetcher }
                    if (reporter != null) single<DiagnosticReporter> { reporter }
                    if (pendingNotifier != null) single<PendingInstallNotifier> { pendingNotifier }
                    if (filesInUse != null) single<FilesInUse> { filesInUse }
                },
            )
        }
    }
}

private class TestDiagnosticReporter : DiagnosticReporter {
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

private data class InstallCall(
    val filePath: String,
    val extOrMime: String,
    val allowUserActionPrompt: Boolean = true,
)

private class RecordingInstaller(
    private val apkInfo: ApkPackageInfo,
    private val outcome: InstallOutcome = InstallOutcome.COMPLETED,
) : Installer by unsupported(Installer::class.java) {
    val installs = mutableListOf<InstallCall>()

    override suspend fun install(
        filePath: String,
        extOrMime: String,
        allowUserActionPrompt: Boolean,
    ): InstallOutcome {
        installs += InstallCall(filePath = filePath, extOrMime = extOrMime, allowUserActionPrompt = allowUserActionPrompt)
        return outcome
    }

    override fun getApkInfoExtractor(): InstallerInfoExtractor = FixedApkInfoExtractor(apkInfo)
}

private class FixedApkInfoExtractor(
    private val apkInfo: ApkPackageInfo,
) : InstallerInfoExtractor {
    override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo = apkInfo
}

private class CorruptedDownloader(
    private val payload: ByteArray,
    private val deliveredFile: File,
) : Downloader by unsupported(Downloader::class.java) {
    var downloadAttempted = false
        private set

    var deliveredPath: String? = null
        private set

    var receivedIdentity: AssetIdentity? = null
        private set

    var receivedSuggestedFileName: String? = null
        private set

    override fun download(
        url: String,
        suggestedFileName: String?,
        bypassMirror: Boolean,
        identity: AssetIdentity?,
    ): Flow<DownloadProgress> {
        downloadAttempted = true
        receivedIdentity = identity
        receivedSuggestedFileName = suggestedFileName

        deliveredFile.parentFile?.mkdirs()
        deliveredFile.writeBytes(payload)
        deliveredPath = deliveredFile.absolutePath
        return flowOf(
            DownloadProgress(
                bytesDownloaded = payload.size.toLong(),
                totalBytes = payload.size.toLong(),
                percent = 100,
            ),
        )
    }

    override suspend fun getDownloadedFilePath(fileName: String): String? = deliveredPath
}

@Suppress("MagicNumber")
private class RefetchingDownloader(
    private val payload: ByteArray,
    private val deliveredFile: File,
) : Downloader by unsupported(Downloader::class.java) {
    private var attempts = 0

    override fun download(
        url: String,
        suggestedFileName: String?,
        bypassMirror: Boolean,
        identity: AssetIdentity?,
    ): Flow<DownloadProgress> =
        flow {
            attempts += 1
            if (attempts == 1) throw AssetSourceGoneException(404)
            deliveredFile.parentFile?.mkdirs()
            deliveredFile.writeBytes(payload)
            emit(
                DownloadProgress(
                    bytesDownloaded = payload.size.toLong(),
                    totalBytes = payload.size.toLong(),
                    percent = 100,
                ),
            )
        }

    override suspend fun getDownloadedFilePath(fileName: String): String? = deliveredFile.absolutePath
}

private class StaticTweaksRepository(
    private val installerType: InstallerType,
) : TweaksRepository by unsupported(TweaksRepository::class.java) {
    override fun getAutoUpdateEnabled(): Flow<Boolean> = flowOf(true)

    override fun getDefaultInstallerAutoUpdateEnabled(): Flow<Boolean> = flowOf(true)

    override fun getAutoUpdateAllowMetered(): Flow<Boolean> = flowOf(true)

    override fun getInstallerType(): Flow<InstallerType> = flowOf(installerType)
}

private class RecordingInstalledAppsRepository(
    initialApps: List<InstalledApp>,
) : InstalledAppsRepository by unsupported(InstalledAppsRepository::class.java) {
    constructor(trackedApp: InstalledApp) : this(listOf(trackedApp))

    val stagedInstalls = mutableListOf<StagedInstallCall>()
    val pendingStatusClears = mutableListOf<String>()
    var lastUpdatedApp: InstalledApp? = null
    private val appsByPackage = initialApps.associateBy { it.packageName }.toMutableMap()

    override fun getAppsWithUpdates(): Flow<List<InstalledApp>> = flowOf(appsByPackage.values.toList())

    override suspend fun getAppByPackage(packageName: String): InstalledApp? = appsByPackage[packageName]

    override suspend fun updateApp(app: InstalledApp) {
        lastUpdatedApp = app
        appsByPackage[app.packageName] = app
    }

    override suspend fun stageInstall(
        packageName: String,
        path: String,
        version: String?,
        assetName: String?,
        releaseId: Long?,
        assetId: Long?,
        releasePublishedAt: String?,
        assetDigest: String?,
        versionCode: Long?,
    ) {
        val current = appsByPackage[packageName]
        if (current != null) {
            appsByPackage[packageName] =
                current.copy(
                    isPendingInstall = true,
                    pendingInstallFilePath = path,
                    pendingInstallVersion = version,
                    pendingInstallAssetName = assetName,
                    pendingInstallReleaseId = releaseId,
                    pendingInstallAssetId = assetId,
                    pendingInstallAssetDigest = assetDigest,
                    pendingInstallReleasePublishedAt = releasePublishedAt,
                    pendingInstallVersionCode = versionCode,
                    pendingInstallStartedAt = null,
                )
        }
        stagedInstalls +=
            StagedInstallCall(
                packageName = packageName,
                path = path,
                version = version,
                assetName = assetName,
                releaseId = releaseId,
                assetId = assetId,
                releasePublishedAt = releasePublishedAt,
                assetDigest = assetDigest,
                versionCode = versionCode,
            )
    }

    override suspend fun updatePendingStatus(
        packageName: String,
        isPending: Boolean,
    ) {
        if (!isPending) pendingStatusClears += packageName
    }
}

private class RecordingSystemInstallSerializer : SystemInstallSerializer by unsupported(SystemInstallSerializer::class.java) {
    val completedPackages = mutableListOf<String>()

    override suspend fun awaitFreeAndMarkPending(
        packageName: String,
        timeoutMs: Long,
    ) = Unit

    override fun markCompleted(packageName: String) {
        completedPackages += packageName
    }
}

private class RecordingPendingInstallNotifier : PendingInstallNotifier {
    val notifiedPackages = mutableListOf<String>()

    override fun notifyPending(notice: PendingInstallNotice) {
        notifiedPackages += notice.packageName
    }

    override fun clearPending(packageName: String) = Unit
}

private data class StagedInstallCall(
    val packageName: String,
    val path: String,
    val version: String?,
    val assetName: String?,
    val releaseId: Long?,
    val assetId: Long?,
    val releasePublishedAt: String?,
    val assetDigest: String?,
    val versionCode: Long?,
)

private object NoOpSystemInstallSerializer : SystemInstallSerializer by unsupported(SystemInstallSerializer::class.java) {
    override suspend fun awaitFreeAndMarkPending(
        packageName: String,
        timeoutMs: Long,
    ) = Unit

    override fun markCompleted(packageName: String) = Unit
}

// Only the install boundary of AutoUpdateWorker is under test: every other interface member is
// outside the fixture and fails loudly if the worker starts using it.
private fun <T : Any> unsupported(interfaceType: Class<T>): T =
    requireNotNull(
        interfaceType.cast(
            Proxy.newProxyInstance(interfaceType.classLoader, arrayOf<Class<*>>(interfaceType)) { proxy, method, args ->
                when (method.name) {
                    "toString" -> "unsupported ${interfaceType.simpleName}"

                    "hashCode" -> System.identityHashCode(proxy)

                    "equals" -> proxy === args?.firstOrNull()

                    else -> throw UnsupportedOperationException(
                        "${interfaceType.simpleName}.${method.name} is outside the install-boundary fixture",
                    )
                }
            },
        ),
    ) {
        "the proxy for ${interfaceType.name} must implement the interface it was created for"
    }

private fun installedApp(digest: String?): InstalledApp =
    InstalledApp(
        packageName = PACKAGE_NAME,
        repoId = 1L,
        repoName = "sample",
        repoOwner = "sample-owner",
        repoOwnerAvatarUrl = "https://example.invalid/avatar.png",
        repoDescription = null,
        primaryLanguage = "Kotlin",
        repoUrl = "https://example.invalid/sample",
        installedVersion = "1.0.0",
        installedAssetName = "sample-1.0.0.apk",
        installedAssetUrl = "https://example.invalid/sample-1.0.0.apk",
        latestVersion = LATEST_VERSION,
        latestAssetName = ASSET_NAME,
        latestAssetUrl = "https://example.invalid/$ASSET_NAME",
        latestAssetSize = 10L,
        latestAssetDigest = digest,
        appName = APP_NAME,
        installSource = InstallSource.MANUAL,
        installedAt = 1L,
        lastCheckedAt = 1L,
        lastUpdatedAt = 1L,
        isUpdateAvailable = true,
        signingFingerprint = SIGNING_FINGERPRINT,
        systemArchitecture = SystemArchitecture.AARCH64.name,
        fileExtension = "apk",
        latestVersionCode = 2L,
    )

private const val UNSIGNED_BYTE_MASK = 0xff

private fun sha256Hex(payload: ByteArray): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(payload)
        .joinToString("") { byte -> "%02x".format(byte.toInt() and UNSIGNED_BYTE_MASK) }

private const val PACKAGE_NAME = "zed.rainxch.githubstore.sample"
private const val APP_NAME = "Sample"
private const val LATEST_VERSION = "2.0.0"
private const val ASSET_NAME = "sample-2.0.0.apk"
private const val SIGNING_FINGERPRINT = "AA:BB:CC:DD"
private const val ROOT_PREFS = "ghs_root_prefs"
private const val ROOT_GRANTED_BEFORE = "root_granted_before"
private const val RELEASE_BYTES = "the release asset bytes the declared digest describes"
private const val CORRUPTED_BYTES = "bytes served for the same asset name that hash differently"

private val declaredDigest = "sha256:" + sha256Hex(RELEASE_BYTES.toByteArray())
private val corruptedDigest = "sha256:" + sha256Hex(CORRUPTED_BYTES.toByteArray())
