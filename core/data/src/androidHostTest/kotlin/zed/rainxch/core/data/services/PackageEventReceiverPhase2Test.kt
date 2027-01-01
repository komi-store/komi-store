package zed.rainxch.core.data.services

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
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
import zed.rainxch.core.data.local.db.dao.ExternalLinkDao
import zed.rainxch.core.domain.diagnostics.DiagnosticEvent
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.PendingInstallNotice
import zed.rainxch.core.domain.system.PendingInstallNotifier
import zed.rainxch.core.domain.system.SystemInstallSerializer
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Suppress("MagicNumber", "TooManyFunctions")
class PackageEventReceiverPhase2Test {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Before
    fun setUp() {
        PackageEventReceiver.clearEventDedupForTests()
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun deltaBackfillIsJoinedBeforeTheHandleReturns() =
        runBlocking {
            var scanFinished = false
            val external =
                FakeExternalImport(
                    onDeltaScan = {
                        delay(30L)
                        scanFinished = true
                    },
                )
            val receiver = receiver(external = external)

            withTimeout(2_000L) {
                receiver.handlePackageEvent(Intent.ACTION_PACKAGE_ADDED, "com.example.untracked")
            }

            assertTrue(scanFinished, "goAsync must not finish before the tracked delta backfill completes")
        }

    @Test
    fun concurrentDoubleDeliveryWithBackfillLongerThanTheDedupWindowStillScansOnce() =
        runBlocking {
            var scans = 0
            val firstStarted = CompletableDeferred<Unit>()
            val external =
                FakeExternalImport(
                    onDeltaScan = {
                        scans += 1
                        if (scans == 1) {
                            firstStarted.complete(Unit)
                            delay(1_700L)
                        }
                    },
                )
            val receiver = receiver(external = external, backfillWaitMs = 3_000L)

            val first =
                launch {
                    receiver.handlePackageEvent(Intent.ACTION_PACKAGE_ADDED, "com.example.slow")
                }
            withTimeout(2_000L) { firstStarted.await() }
            val second =
                async(start = CoroutineStart.UNDISPATCHED) {
                    receiver.handlePackageEvent(Intent.ACTION_PACKAGE_ADDED, "com.example.slow")
                }
            first.join()
            second.await()

            assertEquals(
                1,
                scans,
                "the second broadcast arrived within the dedup window even though it waited for the slow first lock",
            )
        }

    @Test
    fun duplicateManifestAndDynamicDeliveryOnlyScansOnce() =
        runBlocking {
            var scans = 0
            val external =
                FakeExternalImport(
                    onDeltaScan = {
                        scans += 1
                    },
                )
            val receiver = receiver(external = external)

            receiver.handlePackageEvent(Intent.ACTION_PACKAGE_ADDED, "com.example.duplicate")
            receiver.handlePackageEvent(Intent.ACTION_PACKAGE_ADDED, "com.example.duplicate")

            assertEquals(1, scans, "manifest + dynamic copies of the same broadcast must be deduplicated")
        }

    @Test
    fun aStuckBackfillIsBoundedInsteadOfHangingGoAsyncForever() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val external =
                FakeExternalImport(
                    onDeltaScan = {
                        started.complete(Unit)
                        release.await()
                    },
                )
            val receiver = receiver(external = external, backfillWaitMs = 60L)

            val handle =
                async {
                    receiver.handlePackageEvent(Intent.ACTION_PACKAGE_ADDED, "com.example.stuck")
                }
            withTimeout(1_000L) { handle.await() }

            assertTrue(started.isCompleted)
            release.complete(Unit)
            Unit
        }

    @Test
    fun aRealPackageBroadcastStillRunsTheBackfill() =
        runBlocking {
            var scans = 0
            val reporter = ReceiverFlushReporter()
            val external =
                FakeExternalImport(
                    onDeltaScan = {
                        scans += 1
                    },
                )
            val receiver = receiver(external)
            startKoin {
                modules(
                    module {
                        single<DiagnosticReporter> { reporter }
                    },
                )
            }
            ContextCompat.registerReceiver(
                context,
                receiver,
                PackageEventReceiver.createIntentFilter(),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            try {
                context.sendBroadcast(
                    Intent(Intent.ACTION_PACKAGE_ADDED)
                        .setData(Uri.parse("package:com.example.real-broadcast")),
                )
                shadowOf(Looper.getMainLooper()).idle()
                withTimeout(3_000L) {
                    while (scans == 0) delay(10L)
                }
                withTimeout(3_000L) {
                    while (reporter.flushCalls == 0) delay(10L)
                }
            } finally {
                context.unregisterReceiver(receiver)
                stopKoin()
            }

            assertEquals(1, scans)
            assertTrue(reporter.flushCalls >= 1)
        }

    @Test
    fun unhandedUpgradeParkIsSettledAndNotificationClearedOnBroadcast() =
        runBlocking {
            val pkg = "com.example.parked.upgrade"
            val parkedApp = parkedUpgradeApp(pkg)
            var settledAt: Long? = null
            var settledTag: String? = null
            var discardedPath: String? = null
            val clearedNotifications = mutableListOf<String>()
            val releasedPackages = mutableListOf<String>()
            val repo =
                object : InstalledAppsRepository by unsupported(InstalledAppsRepository::class.java) {
                    override suspend fun getAppByPackage(packageName: String): InstalledApp? = if (packageName == pkg) parkedApp else null

                    override suspend fun settleInstallFromEvent(
                        packageName: String,
                        tag: String,
                        versionName: String,
                        versionCode: Long,
                        at: Long,
                    ) {
                        settledTag = tag
                        settledAt = at
                    }

                    override suspend fun discardParkedInstall(
                        packageName: String,
                        expectedPath: String?,
                    ): ParkedInstallDisposal {
                        discardedPath = expectedPath
                        return ParkedInstallDisposal.Discarded
                    }
                }
            val monitor =
                object : PackageMonitor by unsupported(PackageMonitor::class.java) {
                    override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? =
                        if (packageName == pkg) {
                            SystemPackageInfo(
                                packageName = pkg,
                                versionName = "2.0.0",
                                versionCode = 200L,
                                isInstalled = true,
                                signingFingerprint = "SHA",
                                lastUpdateTime = 9_876_543L,
                            )
                        } else {
                            null
                        }
                }
            val serializer =
                object : SystemInstallSerializer by unsupported(SystemInstallSerializer::class.java) {
                    override fun markCompleted(packageName: String) = Unit

                    override fun releasePending(packageName: String) {
                        releasedPackages += packageName
                    }
                }
            val receiver =
                PackageEventReceiver(
                    installedAppsRepository = repo,
                    packageMonitor = monitor,
                    externalImportRepository = FakeExternalImport(onDeltaScan = {}),
                    externalLinkDao =
                        object : ExternalLinkDao by unsupported(ExternalLinkDao::class.java) {
                            override suspend fun get(packageName: String) = null
                        },
                    appScope = scope,
                    systemInstallSerializer = serializer,
                    tweaksRepository = tweaks(),
                ).apply {
                    explicitPendingInstallNotifier =
                        object : PendingInstallNotifier {
                            override fun notifyPending(notice: PendingInstallNotice) = Unit

                            override fun clearPending(packageName: String) {
                                clearedNotifications += packageName
                            }
                        }
                }

            receiver.handlePackageEvent(Intent.ACTION_PACKAGE_REPLACED, pkg)

            assertEquals("2.0.0", settledTag)
            assertEquals(9_876_543L, settledAt)
            assertEquals("/data/parked-2.0.0.apk", discardedPath)
            assertEquals(listOf(pkg), clearedNotifications)
            assertEquals(listOf(pkg), releasedPackages)
        }

    @Test
    fun externalInstallBroadcastReliesOnCheckForUpdatesWithoutOverwritingAdvisory() =
        runBlocking {
            val pkg = "com.example.external.override"
            val existing =
                parkedUpgradeApp(pkg).copy(
                    isPendingInstall = false,
                    pendingInstallFilePath = null,
                    pendingInstallVersion = null,
                    pendingInstallAssetName = null,
                    installedVersion = "1.0.0",
                    installedVersionName = "1.0.0",
                    installedVersionCode = 100L,
                    latestVersion = "1.2.0",
                )
            var updatedApp: InstalledApp? = null
            val checksEnabled = MutableStateFlow(false)
            val checkedPackages = mutableListOf<String>()
            var legacyOverwriteCalled = false
            val repo =
                object : InstalledAppsRepository by unsupported(InstalledAppsRepository::class.java) {
                    override suspend fun getAppByPackage(packageName: String): InstalledApp? = if (packageName == pkg) existing else null

                    override suspend fun <T> executeInTransaction(block: suspend () -> T): T = block()

                    override suspend fun updateApp(app: InstalledApp) {
                        updatedApp = app
                    }

                    override suspend fun checkForUpdates(
                        packageName: String,
                        demand: zed.rainxch.core.domain.scheduling.TaskDemand?,
                        userInitiated: Boolean,
                    ): Boolean {
                        checkedPackages += packageName
                        return false
                    }

                    override suspend fun updateInstalledVersion(
                        packageName: String,
                        installedVersion: String,
                        installedVersionName: String?,
                        installedVersionCode: Long,
                        isUpdateAvailable: Boolean,
                    ) {
                        legacyOverwriteCalled = true
                    }
                }
            val monitor =
                object : PackageMonitor by unsupported(PackageMonitor::class.java) {
                    override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? =
                        if (packageName == pkg) {
                            SystemPackageInfo(
                                packageName = pkg,
                                versionName = "1.5.0",
                                versionCode = 150L,
                                isInstalled = true,
                                signingFingerprint = "SHA",
                                lastUpdateTime = 9_999_999L,
                            )
                        } else {
                            null
                        }
                }
            val serializer =
                object : SystemInstallSerializer by unsupported(SystemInstallSerializer::class.java) {
                    override fun markCompleted(packageName: String) = Unit

                    override fun releasePending(packageName: String) = Unit
                }
            val receiver =
                PackageEventReceiver(
                    installedAppsRepository = repo,
                    packageMonitor = monitor,
                    externalImportRepository = FakeExternalImport(onDeltaScan = {}),
                    externalLinkDao =
                        object : ExternalLinkDao by unsupported(ExternalLinkDao::class.java) {
                            override suspend fun get(packageName: String) = null
                        },
                    appScope = scope,
                    systemInstallSerializer = serializer,
                    tweaksRepository = tweaks(checksEnabled),
                )

            receiver.handlePackageEvent(Intent.ACTION_PACKAGE_REPLACED, pkg)

            assertEquals(150L, updatedApp?.installedVersionCode)
            assertTrue(checkedPackages.isEmpty(), "Check automatically is off")

            checksEnabled.value = true
            PackageEventReceiver.clearEventDedupForTests()
            receiver.handlePackageEvent(Intent.ACTION_PACKAGE_REPLACED, pkg)

            assertEquals(listOf(pkg), checkedPackages)
            assertEquals(false, legacyOverwriteCalled)
        }

    @Test
    fun uninstallingAnotherCopyKeepsADownloadThatWaitsForItsFirstInstall() =
        runBlocking {
            val waiting = parkedUpgradeApp("com.example.waiting").copy(installedVersion = "")
            val installed = parkedUpgradeApp("com.example.installed")
            val removed = mutableListOf<String>()
            val repo =
                object : InstalledAppsRepository by unsupported(InstalledAppsRepository::class.java) {
                    override suspend fun getAppByPackage(packageName: String): InstalledApp? =
                        listOf(waiting, installed).find { it.packageName == packageName }

                    override suspend fun discardParkedInstall(
                        packageName: String,
                        expectedPath: String?,
                    ): ParkedInstallDisposal {
                        removed += "file of $packageName"
                        return ParkedInstallDisposal.Discarded
                    }

                    override suspend fun deleteInstalledApp(packageName: String) {
                        removed += packageName
                    }
                }
            val receiver = receiver(external = FakeExternalImport(onDeltaScan = {}), repository = repo)

            receiver.handlePackageEvent(Intent.ACTION_PACKAGE_FULLY_REMOVED, waiting.packageName)
            assertTrue(removed.isEmpty(), "$removed")

            receiver.handlePackageEvent(Intent.ACTION_PACKAGE_FULLY_REMOVED, installed.packageName)
            assertEquals(listOf("file of ${installed.packageName}", installed.packageName), removed)
        }

    @Test
    fun createIntentFilterMatchesPackageEventsAndExcludesSelfReplaced() {
        val filter = PackageEventReceiver.createIntentFilter()

        assertTrue(filter.hasAction(Intent.ACTION_PACKAGE_ADDED))
        assertTrue(filter.hasAction(Intent.ACTION_PACKAGE_REPLACED))
        assertTrue(filter.hasAction(Intent.ACTION_PACKAGE_FULLY_REMOVED))
        assertTrue(filter.hasDataScheme("package"))
        assertEquals(false, filter.hasAction(Intent.ACTION_MY_PACKAGE_REPLACED))

        val packageEvents =
            listOf(
                Intent.ACTION_PACKAGE_ADDED,
                Intent.ACTION_PACKAGE_REPLACED,
                Intent.ACTION_PACKAGE_FULLY_REMOVED,
            )
        packageEvents.forEach { action ->
            val matched =
                filter.match(
                    context.contentResolver,
                    Intent(action).setData(Uri.parse("package:com.example.app")),
                    false,
                    "test",
                )
            assertTrue(matched >= 0, "$action with package: scheme must match createIntentFilter()")
        }
        val selfReplacedNoScheme =
            filter.match(context.contentResolver, Intent(Intent.ACTION_MY_PACKAGE_REPLACED), false, "test")
        assertTrue(selfReplacedNoScheme < 0, "ACTION_MY_PACKAGE_REPLACED must stay manifest-only")
    }

    private fun parkedUpgradeApp(pkg: String): InstalledApp =
        InstalledApp(
            packageName = pkg,
            repoId = 10L,
            repoName = "app",
            repoOwner = "acme",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://github.com/acme/app",
            installedVersion = "1.0.0",
            installedAssetName = "app-1.0.0.apk",
            installedAssetUrl = "https://dl/1.0.0.apk",
            latestVersion = "2.0.0",
            latestAssetName = "app-2.0.0.apk",
            latestAssetUrl = "https://dl/2.0.0.apk",
            latestAssetSize = 1_000L,
            latestVersionCode = 200L,
            appName = "App",
            installSource = InstallSource.THIS_APP,
            installedAt = 100L,
            lastCheckedAt = 100L,
            lastUpdatedAt = 100L,
            isUpdateAvailable = true,
            signingFingerprint = "SHA",
            systemArchitecture = "ARM64",
            fileExtension = "apk",
            isPendingInstall = true,
            installedVersionName = "1.0.0",
            installedVersionCode = 100L,
            pendingInstallFilePath = "/data/parked-2.0.0.apk",
            pendingInstallVersion = "2.0.0",
            pendingInstallAssetName = "app-2.0.0.apk",
            pendingInstallReleaseId = 20L,
            pendingInstallAssetId = 21L,
            pendingInstallAssetDigest = "sha256:fb04dcb6970e4c3d1873de51fd5a50d7bb46b3383113602665c350ec40b5f990",
            pendingInstallStartedAt = null,
            pendingInstallVersionCode = 200L,
        )

    private fun receiver(
        external: ExternalImportRepository,
        backfillWaitMs: Long = 1_000L,
        repository: InstalledAppsRepository =
            object : InstalledAppsRepository by unsupported(InstalledAppsRepository::class.java) {
                override suspend fun getAppByPackage(packageName: String): InstalledApp? = null
            },
    ): PackageEventReceiver =
        PackageEventReceiver(
            installedAppsRepository = repository,
            packageMonitor = object : PackageMonitor by unsupported(PackageMonitor::class.java) {},
            externalImportRepository = external,
            externalLinkDao =
                object : ExternalLinkDao by unsupported(ExternalLinkDao::class.java) {
                    override suspend fun get(packageName: String) = null
                },
            appScope = scope,
            systemInstallSerializer =
                object : SystemInstallSerializer by unsupported(SystemInstallSerializer::class.java) {
                    override fun markCompleted(packageName: String) = Unit
                },
            tweaksRepository = tweaks(),
            backfillWaitMs = backfillWaitMs,
        )

    private fun tweaks(updateCheckEnabled: Flow<Boolean> = flowOf(true)): TweaksRepository =
        object : TweaksRepository by unsupported(TweaksRepository::class.java) {
            override fun getUpdateCheckEnabled(): Flow<Boolean> = updateCheckEnabled
        }

    private class FakeExternalImport(
        private val onDeltaScan: suspend (Set<String>) -> Unit,
    ) : ExternalImportRepository by unsupported(ExternalImportRepository::class.java) {
        override suspend fun unlink(packageName: String) = Unit

        override suspend fun runDeltaScan(changedPackageNames: Set<String>): zed.rainxch.core.domain.system.ScanResult {
            onDeltaScan(changedPackageNames)
            return zed.rainxch.core.domain.system.ScanResult(
                totalCandidates = changedPackageNames.size,
                newCandidates = 0,
                autoLinked = 0,
                pendingReview = 0,
                durationMillis = 0,
                permissionGranted = true,
            )
        }
    }
}

private class ReceiverFlushReporter : DiagnosticReporter {
    var flushCalls: Int = 0
        private set

    override fun report(event: DiagnosticEvent) = Unit

    override suspend fun flush() {
        flushCalls += 1
    }
}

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
