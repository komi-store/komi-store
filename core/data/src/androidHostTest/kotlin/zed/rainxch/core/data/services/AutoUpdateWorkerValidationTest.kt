package zed.rainxch.core.data.services

import android.content.Context
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import zed.rainxch.core.data.network.AndroidDigestVerifier
import zed.rainxch.core.data.services.root.RootServiceManager
import zed.rainxch.core.data.services.root.model.RootStatus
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
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.utils.AssetFileName
import java.io.File
import java.lang.reflect.Proxy
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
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
                    single<DigestVerifier> { AndroidDigestVerifier() }
                    single<TweaksRepository> { StaticTweaksRepository(InstallerType.ROOT) }
                    single<SystemInstallSerializer> { NoOpSystemInstallSerializer }
                    single { rootServiceManager }
                },
            )
        }

        rootServiceManager.refreshStatus()
        runBlocking {
            withTimeoutOrNull(ROOT_READY_TIMEOUT_MS) {
                rootServiceManager.status.first { it == RootStatus.READY }
            }
        }
        assertEquals(
            RootStatus.READY,
            rootServiceManager.status.value,
            "the fixture must expose a ready silent-install capability before the worker runs",
        )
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
            startKoin {
                modules(
                    module {
                        single<InstalledAppsRepository> { RecordingInstalledAppsRepository(untrackedDigestApp) }
                        single<Installer> { installer }
                        single<Downloader> { freshDownloader }
                        single<DigestVerifier> { AndroidDigestVerifier() }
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
        }
}

private data class InstallCall(
    val filePath: String,
    val extOrMime: String,
)

private class RecordingInstaller(
    private val apkInfo: ApkPackageInfo,
) : Installer by unsupported(Installer::class.java) {
    val installs = mutableListOf<InstallCall>()

    override suspend fun install(
        filePath: String,
        extOrMime: String,
    ): InstallOutcome {
        installs += InstallCall(filePath = filePath, extOrMime = extOrMime)
        return InstallOutcome.COMPLETED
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

private class StaticTweaksRepository(
    private val installerType: InstallerType,
) : TweaksRepository by unsupported(TweaksRepository::class.java) {
    override fun getAutoUpdateEnabled(): Flow<Boolean> = flowOf(true)

    override fun getInstallerType(): Flow<InstallerType> = flowOf(installerType)
}

private class RecordingInstalledAppsRepository(
    private val trackedApp: InstalledApp,
) : InstalledAppsRepository by unsupported(InstalledAppsRepository::class.java) {
    override fun getAppsWithUpdates(): Flow<List<InstalledApp>> = flowOf(listOf(trackedApp))

    override suspend fun getAppByPackage(packageName: String): InstalledApp? = trackedApp

    override suspend fun updateApp(app: InstalledApp) = Unit

    override suspend fun updatePendingStatus(
        packageName: String,
        isPending: Boolean,
    ) = Unit
}

private object NoOpSystemInstallSerializer : SystemInstallSerializer by unsupported(SystemInstallSerializer::class.java) {
    override suspend fun awaitFreeAndMarkPending(
        packageName: String,
        timeoutMs: Long,
    ) = Unit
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
private const val ROOT_READY_TIMEOUT_MS = 10_000L
private const val RELEASE_BYTES = "the release asset bytes the declared digest describes"
private const val CORRUPTED_BYTES = "bytes served for the same asset name that hash differently"

private val declaredDigest = "sha256:" + sha256Hex(RELEASE_BYTES.toByteArray())
private val corruptedDigest = "sha256:" + sha256Hex(CORRUPTED_BYTES.toByteArray())
