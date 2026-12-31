@file:Suppress("MagicNumber", "TooManyFunctions", "FunctionNaming")

package zed.rainxch.core.data.services

import android.content.Context
import android.net.Uri
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.download.CustomFolderDownloads
import zed.rainxch.core.data.download.DownloadDirectoryFallbackKinds
import zed.rainxch.core.data.download.DownloadFailureException
import zed.rainxch.core.data.download.DownloadFileKeyLock
import zed.rainxch.core.data.download.PartialNaming
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.local.db.dao.CacheDao
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.entities.CacheEntryEntity
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.repository.CacheRepositoryImpl
import zed.rainxch.core.domain.diagnostics.DiagnosticEvent
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.FileLocationsProvider
import zed.rainxch.core.domain.system.OrchestratedDownload
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class AndroidDownloadDirectoryFallbackTest {
    private lateinit var context: Context
    private lateinit var ksafe: KSafe
    private lateinit var ksafeFileName: String

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        ksafeFileName = "ghs_download_fallback_test_${System.nanoTime()}"
        ksafe = KSafe(context = context, fileName = ksafeFileName)
    }

    @Test
    fun default_download_directory_is_external_and_self_heals_after_deletion() {
        val provider = AndroidFileLocationsProvider(context, ksafe)
        val external = File(provider.appDownloadsDir())
        val externalRoot = context.getExternalFilesDir(null)?.absolutePath.orEmpty()
        assertTrue(external.isDirectory)
        if (externalRoot.isNotEmpty()) {
            assertTrue(
                external.absolutePath.startsWith(externalRoot),
                "normal devices must keep using the external app files directory",
            )
        }

        assertTrue(external.deleteRecursively())
        val recreated = File(provider.appDownloadsDir())

        assertEquals(external.absolutePath, recreated.absolutePath)
        assertTrue(recreated.isDirectory, "deleting the external directory must trigger a Binder rebuild")
    }

    @Test
    fun sticky_internal_fallback_persists_across_providers_and_exposes_switch() {
        val provider = AndroidFileLocationsProvider(context)
        val external = File(provider.appDownloadsDir()).apply { mkdirs() }
        val internal = File(provider.internalDownloadsDir())

        provider.activateInternalDownloadFallback()

        assertTrue(provider.isInternalDownloadFallbackActive())
        assertEquals(internal.absolutePath, provider.appDownloadsDir())
        assertTrue(external.isDirectory, "the old external directory still exists before cleanup")

        val secondProvider = AndroidFileLocationsProvider(context)
        assertTrue(secondProvider.isInternalDownloadFallbackActive(), "the fallback must survive a new provider")
        assertEquals(internal.absolutePath, secondProvider.appDownloadsDir())

        secondProvider.setInternalDownloadFallbackActive(false)
        val thirdProvider = AndroidFileLocationsProvider(context)
        assertFalse(thirdProvider.isInternalDownloadFallbackActive())
        assertNotEquals(internal.absolutePath, thirdProvider.appDownloadsDir())
    }

    @Test
    fun clearable_files_come_from_the_external_and_the_internal_directory() {
        val provider = AndroidFileLocationsProvider(context, ksafe)
        val external = File(provider.appDownloadsDir()).apply { mkdirs() }
        val internal = File(provider.internalDownloadsDir()).apply { mkdirs() }
        val oldExternal = File(external, "old.apk").apply { writeBytes(ByteArray(8)) }
        val oldInternal = File(internal, "parked.apk").apply { writeBytes(ByteArray(8)) }
        val oldExternalPart =
            File(external, PartialNaming.part("owner_repo_old.apk")).apply { writeBytes(ByteArray(8)) }
        val oldExternalMeta =
            File(external, PartialNaming.meta("owner_repo_old.apk")).apply { writeText("size=8") }
        val oldInternalPart =
            File(internal, PartialNaming.part("owner_repo_parked.apk")).apply { writeBytes(ByteArray(8)) }

        val expected = listOf(oldExternal, oldInternal, oldExternalPart, oldExternalMeta, oldInternalPart)
        assertTrue(provider.clearableFiles().containsAll(expected.map { it.absolutePath }))
    }

    @Test
    fun clear_cache_deletes_completed_apks_and_keeps_parked_ones() =
        runBlocking {
            val provider = AndroidFileLocationsProvider(context, ksafe)
            val external = File(provider.appDownloadsDir()).apply { mkdirs() }
            val internal = File(provider.internalDownloadsDir()).apply { mkdirs() }
            val completed = File(external, "owner_repo_completed.apk").apply { writeBytes(ByteArray(16)) }
            val parked = File(internal, "owner_repo_parked.apk").apply { writeBytes(ByteArray(16)) }
            val externalPart =
                File(external, PartialNaming.part("owner_repo_old.apk")).apply { writeBytes(ByteArray(4)) }
            val internalPart =
                File(internal, PartialNaming.part("owner_repo_old.apk")).apply { writeBytes(ByteArray(4)) }
            val internalMeta =
                File(internal, PartialNaming.meta("owner_repo_old.apk")).apply { writeText("size=4") }
            val repository =
                CacheRepositoryImpl(
                    logger = NoOpLogger,
                    fileLocationsProvider = provider,
                    cacheManager = CacheManager(FakeCacheDao()),
                    installedAppsDao =
                        stub<InstalledAppDao>("getAllInstalledApps", flowOf(listOf(parkedApp(parked.absolutePath)))),
                    downloadOrchestrator =
                        stub<DownloadOrchestrator>(
                            "getDownloads",
                            MutableStateFlow(emptyMap<String, OrchestratedDownload>()),
                        ),
                    fileKeyLock = DownloadFileKeyLock(),
                    customFolderDownloads = CustomFolderDownloads(ksafe, provider),
                )

            assertTrue(repository.clearCache())

            assertFalse(completed.exists(), "a finished APK must be deleted")
            assertTrue(parked.exists(), "an APK that waits to be installed must survive clearCache")
            assertFalse(externalPart.exists(), "old external orphan partial must be cleaned")
            assertFalse(internalPart.exists(), "internal orphan partial must be cleaned")
            assertFalse(internalMeta.exists(), "internal orphan sidecar must be cleaned")
        }

    @Test
    fun downloader_looks_up_reclaims_and_discards_in_both_download_directories() =
        runBlocking {
            val provider = AndroidFileLocationsProvider(context, ksafe)
            val internal = File(provider.internalDownloadsDir()).apply { mkdirs() }
            val external = File(provider.externalDownloadsDir()).apply { mkdirs() }
            val downloader =
                AndroidDownloader(
                    files = provider,
                    tokenStore = NoOpTokenStore,
                    digestVerifier = NoOpDigestVerifier,
                )

            val internalName = "owner_repo_internal.apk"
            val externalName = "owner_repo_external.apk"
            val internalFile = File(internal, internalName).apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val externalFile = File(external, externalName).apply { writeBytes(byteArrayOf(4, 5, 6)) }

            assertEquals(internalFile.absolutePath, downloader.getDownloadedFilePath(internalName))
            assertEquals(externalFile.absolutePath, downloader.getDownloadedFilePath(externalName))

            val internalPart = File(internal, PartialNaming.part(internalName)).apply { writeBytes(byteArrayOf(1)) }
            val externalPart = File(external, PartialNaming.part(externalName)).apply { writeBytes(byteArrayOf(2)) }

            assertTrue(downloader.reclaimOrphanedPartials(claimedNames = emptySet()) >= 2)
            assertFalse(internalPart.exists())
            assertFalse(externalPart.exists())

            File(internal, PartialNaming.part(internalName)).writeBytes(byteArrayOf(1))
            File(internal, PartialNaming.meta(internalName)).writeText("assetId=1\nsize=1\n")
            File(external, PartialNaming.part(externalName)).writeBytes(byteArrayOf(2))
            File(external, PartialNaming.meta(externalName)).writeText("assetId=2\nsize=1\n")
            downloader.discardPartial(internalName)
            downloader.discardPartial(externalName)
            assertFalse(File(internal, PartialNaming.part(internalName)).exists())
            assertFalse(File(external, PartialNaming.part(externalName)).exists())
        }

    @Test
    fun android_downloader_preflight_fails_locally_when_external_and_internal_are_unusable() =
        runBlocking {
            val root =
                java.nio.file.Files
                    .createTempDirectory("komi-android-dir-fatal")
                    .toFile()
            val external = File(root, "external-not-dir").apply { writeText("x") }
            val internal = File(root, "internal-not-dir").apply { writeText("x") }
            try {
                val files = TwoDirectoryFileLocations(external, internal)
                val reporter = RecordingFallbackReporter()
                val downloader =
                    AndroidDownloader(
                        files = files,
                        tokenStore = NoOpTokenStore,
                        digestVerifier = NoOpDigestVerifier,
                        diagnosticReporter = reporter,
                    )

                val error =
                    assertFailsWith<DownloadFailureException> {
                        downloader
                            .download(
                                url = "https://objects.githubusercontent.com/app.apk",
                                suggestedFileName = "app.apk",
                                bypassMirror = true,
                                identity = null,
                            ).collect {}
                    }

                assertEquals(FailureCode.InsufficientStorage, error.failureCode)
                assertTrue(error.targetDirectoryUnavailable)
                assertTrue(files.fallbackActive)
                val events = reporter.events.filterIsInstance<SchedulingFallbackEvent>()
                assertTrue(events.any { it.fallbackKind == DownloadDirectoryFallbackKinds.EXTERNAL_DIR_FALLBACK })
                assertTrue(events.any { it.fallbackKind == DownloadDirectoryFallbackKinds.LOCAL_DIR_UNAVAILABLE })
            } finally {
                root.deleteRecursively()
            }
        }

    @Test
    fun android_downloader_rebuilds_deleted_external_directory_and_completes() =
        runBlocking {
            val provider = AndroidFileLocationsProvider(context, ksafe)
            val external = File(provider.appDownloadsDir())
            assertTrue(external.deleteRecursively())
            val downloader =
                AndroidDownloader(
                    files = provider,
                    tokenStore = NoOpTokenStore,
                    digestVerifier = NoOpDigestVerifier,
                    proxyConfigProvider = { ProxyConfig.None },
                    downloadClientFactory = { fakeOkHttpClient() },
                )
            val fileName = "owner_repo_app.apk"

            downloader
                .download(
                    url = "https://objects.githubusercontent.com/owner/repo/releases/download/v1/app.apk",
                    suggestedFileName = fileName,
                    bypassMirror = true,
                    identity = AssetIdentity(assetId = 1L, digest = null, size = 9L),
                ).collect {}

            val destination = File(provider.appDownloadsDir(), fileName)
            assertTrue(destination.exists(), "the download must recreate the deleted external directory")
            assertEquals(9, destination.length().toInt())
            assertFalse(File(provider.appDownloadsDir(), PartialNaming.part(fileName)).exists())
        }

    @Test
    fun android_downloader_preflight_switches_to_internal_and_reports_fallback() =
        runBlocking {
            val root =
                java.nio.file.Files
                    .createTempDirectory("komi-android-dir-fallback")
                    .toFile()
            val external = File(root, "external-not-dir").apply { writeText("x") }
            val internal = File(root, "internal")
            try {
                val files = TwoDirectoryFileLocations(external, internal)
                val reporter = RecordingFallbackReporter()
                val downloader =
                    AndroidDownloader(
                        files = files,
                        tokenStore = NoOpTokenStore,
                        digestVerifier = NoOpDigestVerifier,
                        diagnosticReporter = reporter,
                        proxyConfigProvider = { ProxyConfig.None },
                        downloadClientFactory = { fakeOkHttpClient() },
                    )
                val fileName = "owner_repo_app.apk"

                downloader
                    .download(
                        url = "https://objects.githubusercontent.com/owner/repo/releases/download/v1/app.apk",
                        suggestedFileName = fileName,
                        bypassMirror = true,
                        identity = AssetIdentity(assetId = 1L, digest = null, size = 9L),
                    ).collect {}

                assertTrue(files.fallbackActive)
                val destination = File(files.internalDownloadsDir(), fileName)
                assertTrue(destination.exists())
                assertEquals(9, destination.length().toInt())
                val events = reporter.events.filterIsInstance<SchedulingFallbackEvent>()
                assertTrue(events.any { it.fallbackKind == DownloadDirectoryFallbackKinds.EXTERNAL_DIR_FALLBACK })
            } finally {
                root.deleteRecursively()
            }
        }

    @Test
    fun android_downloader_switches_to_internal_when_external_dir_deleted_mid_download() =
        runBlocking {
            val root =
                java.nio.file.Files
                    .createTempDirectory("komi-coloros-mid-delete")
                    .toFile()
            val external = File(root, "external").apply { mkdirs() }
            val internal = File(root, "internal").apply { mkdirs() }
            try {
                val files = TwoDirectoryFileLocations(external, internal)
                val reporter = RecordingFallbackReporter()
                var attempts = 0
                val client =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { chain ->
                            attempts += 1
                            if (attempts == 1) {
                                // Simulate ColorOS deleting the external app download directory during transfer.
                                external.deleteRecursively()
                                // Replace with a regular file so recreate cannot silently mask the broken external root.
                                external.writeText("removed-by-os")
                            }
                            Response
                                .Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Length", "9")
                                .body("123456789".toResponseBody())
                                .build()
                        }.build()
                val downloader =
                    AndroidDownloader(
                        files = files,
                        tokenStore = NoOpTokenStore,
                        digestVerifier = NoOpDigestVerifier,
                        diagnosticReporter = reporter,
                        proxyConfigProvider = { ProxyConfig.None },
                        downloadClientFactory = { client },
                    )
                val fileName = "owner_repo_coloros.apk"

                downloader
                    .download(
                        url = "https://objects.githubusercontent.com/owner/repo/releases/download/v1/app.apk",
                        suggestedFileName = fileName,
                        bypassMirror = true,
                        identity = AssetIdentity(assetId = 2L, digest = null, size = 9L),
                    ).collect {}

                assertTrue(attempts in 1..2, "download must recover in internal storage within 1-2 attempts (got $attempts)")
                assertTrue(files.fallbackActive)
                val destination = File(files.internalDownloadsDir(), fileName)
                assertTrue(destination.exists())
                assertEquals(9, destination.length().toInt())
                val events = reporter.events.filterIsInstance<SchedulingFallbackEvent>()
                assertTrue(events.any { it.fallbackKind == DownloadDirectoryFallbackKinds.EXTERNAL_DIR_FALLBACK })
            } finally {
                root.deleteRecursively()
            }
        }

    @Test
    fun android_custom_directory_only_accepts_registered_app_controlled_roots() {
        val provider = AndroidFileLocationsProvider(context, ksafe)
        val externalRoot = File(provider.externalDownloadsDir()).apply { mkdirs() }
        val externalCustom = File(externalRoot, "KomiStore").apply { mkdirs() }
        val internalRoot = File(provider.internalDownloadsDir()).apply { mkdirs() }

        assertTrue(provider.isAllowedCustomDownloadDirectory(externalCustom.absolutePath))
        assertTrue(provider.isAllowedCustomDownloadDirectory(File(internalRoot, "sub").absolutePath))
        assertFalse(
            provider.isAllowedCustomDownloadDirectory(
                "content://com.android.externalstorage.documents/tree/primary%3ADownload",
            ),
        )
        assertFalse(provider.isAllowedCustomDownloadDirectory(File(context.filesDir, "outside").absolutePath))
    }

    @Test
    fun android_archive_exporter_streams_completed_files_and_rejects_partials() =
        runBlocking {
            val provider = AndroidFileLocationsProvider(context, ksafe)
            val sourceDir = File(provider.appDownloadsDir()).apply { mkdirs() }
            val source = File(sourceDir, "owner_repo_app.apk").apply { writeText("verified-apk-bytes") }
            val destination = File(context.cacheDir, "exported-app.apk")
            val exporter = AndroidDownloadArchiveExporter(context)

            val result =
                exporter.exportCompletedDownload(
                    sourceFilePath = source.absolutePath,
                    destinationUri = Uri.fromFile(destination).toString(),
                )

            assertTrue(result.isSuccess, "export failed: ${result.exceptionOrNull()}")
            assertEquals("verified-apk-bytes", destination.readText())
            assertTrue(source.exists(), "exporting must copy, not move, the completed download")

            val part = File(sourceDir, PartialNaming.part(source.name)).apply { writeBytes(ByteArray(4)) }
            assertTrue(
                exporter
                    .exportCompletedDownload(
                        sourceFilePath = part.absolutePath,
                        destinationUri = Uri.fromFile(File(context.cacheDir, "bad.apk")).toString(),
                    ).isFailure,
                "a .part file is never a completed export source",
            )
        }
}

private fun fakeOkHttpClient(): OkHttpClient =
    OkHttpClient
        .Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor { chain ->
            Response
                .Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("apk-bytes".toResponseBody())
                .build()
        }.build()

private object NoOpTokenStore : TokenStore {
    override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = emptyFlow()

    override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = null

    override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = null

    override suspend fun save(token: GithubDeviceTokenSuccessDto) = Unit

    override suspend fun clear() = Unit

    override suspend fun isTokenExpired(): Boolean = false
}

private object NoOpDigestVerifier : DigestVerifier {
    override suspend fun computeSha256(filePath: String): String? = null

    override suspend fun verify(
        filePath: String,
        expectedDigest: String,
    ): String? = null
}

private inline fun <reified T : Any> stub(
    getter: String,
    value: Any,
): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        check(method.name == getter) { "Unexpected call: ${method.name}" }
        value
    } as T

private fun parkedApp(path: String) =
    InstalledAppEntity(
        packageName = "com.example.app",
        repoId = 42L,
        repoName = "repo",
        repoOwner = "owner",
        repoOwnerAvatarUrl = "",
        repoDescription = null,
        primaryLanguage = null,
        repoUrl = "https://example.test/owner/repo",
        installedVersion = "1.0.0",
        installedAssetName = null,
        installedAssetUrl = null,
        latestVersion = null,
        latestAssetName = null,
        latestAssetUrl = null,
        latestAssetSize = null,
        appName = "App",
        installSource = InstallSource.THIS_APP,
        signingFingerprint = null,
        installedAt = 0L,
        lastCheckedAt = 0L,
        lastUpdatedAt = 0L,
        isUpdateAvailable = false,
        systemArchitecture = "AARCH64",
        fileExtension = "apk",
        pendingInstallFilePath = path,
    )

private class TwoDirectoryFileLocations(
    private val external: File,
    private val internal: File,
) : FileLocationsProvider {
    var fallbackActive: Boolean = false

    override fun appDownloadsDir(): String = if (fallbackActive) internal.absolutePath else external.absolutePath

    override fun userDownloadsDir(): String = appDownloadsDir()

    override fun externalDownloadsDir(): String = external.absolutePath

    override fun internalDownloadsDir(): String = internal.absolutePath

    override fun isInternalDownloadFallbackActive(): Boolean = fallbackActive

    override fun activateInternalDownloadFallback() {
        fallbackActive = true
    }

    override fun setInternalDownloadFallbackActive(active: Boolean) {
        fallbackActive = active
    }

    override fun setExecutableIfNeeded(path: String) = Unit
}

private class RecordingFallbackReporter : DiagnosticReporter {
    private val recorded = mutableListOf<DiagnosticEvent>()
    val events: List<DiagnosticEvent> get() = recorded.toList()

    override fun report(event: DiagnosticEvent) {
        recorded += event
    }
}

private object NoOpLogger : KomiStoreLogger {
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

private class FakeCacheDao : CacheDao {
    override suspend fun getValid(
        key: String,
        now: Long,
    ): CacheEntryEntity? = null

    override suspend fun getAny(key: String): CacheEntryEntity? = null

    override suspend fun getValidByPrefix(
        prefix: String,
        now: Long,
    ): List<CacheEntryEntity> = emptyList()

    override suspend fun put(entry: CacheEntryEntity) = Unit

    override suspend fun delete(key: String) = Unit

    override suspend fun deleteIfMatches(
        key: String,
        cachedAt: Long,
    ) = Unit

    override suspend fun deleteByPrefix(prefix: String) = Unit

    override suspend fun deleteExpired(now: Long) = Unit

    override suspend fun deleteAll() = Unit
}
