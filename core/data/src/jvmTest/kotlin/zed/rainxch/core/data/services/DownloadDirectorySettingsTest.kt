package zed.rainxch.core.data.services

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Test
import zed.rainxch.core.data.download.DefaultDownloadTargetResolver
import zed.rainxch.core.data.network.StreamDigestVerifier
import zed.rainxch.core.data.repository.TweaksRepositoryImpl
import zed.rainxch.core.data.scheduling.RecordingDiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.TargetDirectoryStatus
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.system.FileLocationsProvider
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadDirectorySettingsTest {
    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("komi-download-settings").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun desktop_custom_writable_directory_is_selected_and_reported() =
        runBlocking {
            val defaultDir = File(root, "default").apply { mkdirs() }
            val customDir = File(root, "custom").apply { mkdirs() }
            val reporter = RecordingDiagnosticReporter()
            val resolver =
                DefaultDownloadTargetResolver(
                    defaultDirProvider = { defaultDir.absolutePath },
                    customDirProvider = { customDir.absolutePath },
                    diagnosticReporter = reporter,
                )

            val snapshot = resolver.resolveForNewDownload()

            assertEquals(customDir.absolutePath, snapshot.directoryPath)
            assertTrue(snapshot.isCustomDirectory)
            assertEquals(TargetDirectoryStatus.Ready, resolver.verifyWritable(snapshot))
            val status = resolver.observeDownloadDirectoryStatus().first()
            assertEquals(customDir.absolutePath, status.effectiveDirectory)
            assertTrue(status.isCustomDirectory)
            assertNull(status.fallbackReason)
            assertTrue(reporter.events.isEmpty())
        }

    @Test
    fun nonexistent_custom_directory_falls_back_to_default_with_status_and_diagnostic() =
        runBlocking {
            val defaultDir = File(root, "default").apply { mkdirs() }
            val missing = File(root, "missing-custom")
            val reporter = RecordingDiagnosticReporter()
            val resolver =
                DefaultDownloadTargetResolver(
                    defaultDirProvider = { defaultDir.absolutePath },
                    customDirProvider = { missing.absolutePath },
                    diagnosticReporter = reporter,
                )

            val snapshot = resolver.resolveForNewDownload()

            assertEquals(defaultDir.absolutePath, snapshot.directoryPath)
            assertFalse(snapshot.isCustomDirectory)
            val status = resolver.observeDownloadDirectoryStatus().first()
            assertEquals(missing.absolutePath, status.configuredDirectory)
            assertEquals(defaultDir.absolutePath, status.effectiveDirectory)
            assertFalse(status.isCustomDirectory)
            assertTrue(status.fallbackReason.orEmpty().contains("does not exist"))
            val event =
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .single { it.fallbackKind == DefaultDownloadTargetResolver.FALLBACK_CUSTOM_DIR }
            assertEquals(DiagnosticSeverity.WARN, event.severity)
            assertEquals(defaultDir.absolutePath, event.extraData["fallbackDir"])
        }

    @Test
    fun unwritable_custom_directory_falls_back_to_default_with_reason() =
        runBlocking {
            val defaultDir = File(root, "default").apply { mkdirs() }
            val customDir = File(root, "custom-unwritable").apply { mkdirs() }
            val reporter = RecordingDiagnosticReporter()
            val resolver =
                DefaultDownloadTargetResolver(
                    defaultDirProvider = { defaultDir.absolutePath },
                    customDirProvider = { customDir.absolutePath },
                    directoryProbe = { dir ->
                        if (dir.absolutePath == customDir.absolutePath) {
                            TargetDirectoryStatus.Unavailable("read-only")
                        } else {
                            DefaultDownloadTargetResolver.defaultDirectoryProbe(dir)
                        }
                    },
                    diagnosticReporter = reporter,
                )

            val snapshot = resolver.resolveForNewDownload()

            assertEquals(defaultDir.absolutePath, snapshot.directoryPath)
            assertFalse(snapshot.isCustomDirectory)
            val status = resolver.observeDownloadDirectoryStatus().first()
            assertEquals("read-only", status.fallbackReason)
            assertTrue(
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .any { it.fallbackKind == DefaultDownloadTargetResolver.FALLBACK_CUSTOM_DIR },
            )
        }

    @Test
    fun saf_content_uri_is_never_used_as_a_download_target() =
        runBlocking {
            val defaultDir = File(root, "default").apply { mkdirs() }
            val reporter = RecordingDiagnosticReporter()
            val resolver =
                DefaultDownloadTargetResolver(
                    defaultDirProvider = { defaultDir.absolutePath },
                    customDirProvider = {
                        "content://com.android.externalstorage.documents/tree/primary%3ADownload"
                    },
                    diagnosticReporter = reporter,
                )

            val snapshot = resolver.resolveForNewDownload()

            assertEquals(defaultDir.absolutePath, snapshot.directoryPath)
            assertFalse(snapshot.isCustomDirectory)
            assertFalse(snapshot.directoryPath.contains("content://"))
            val status = resolver.observeDownloadDirectoryStatus().first()
            assertTrue(status.fallbackReason.orEmpty().contains("URI"))
            assertTrue(
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .any { it.fallbackKind == DefaultDownloadTargetResolver.FALLBACK_CUSTOM_DIR },
            )
        }

    @Test
    fun sticky_internal_fallback_and_custom_directory_coexist_and_reset_restores_default() =
        runBlocking {
            val externalDefault = File(root, "external-default").apply { mkdirs() }
            val internalDefault = File(root, "internal-default").apply { mkdirs() }
            val customDir = File(root, "custom").apply { mkdirs() }
            var customPath: String? = customDir.absolutePath
            var internalFallback = true
            val resolver =
                DefaultDownloadTargetResolver(
                    defaultDirProvider = {
                        if (internalFallback) internalDefault.absolutePath else externalDefault.absolutePath
                    },
                    customDirProvider = { customPath },
                    internalFallbackActiveProvider = { internalFallback },
                )

            val customSnapshot = resolver.resolveForNewDownload()
            assertEquals(customDir.absolutePath, customSnapshot.directoryPath)
            assertTrue(customSnapshot.isCustomDirectory)
            var status = resolver.observeDownloadDirectoryStatus().first()
            assertTrue(status.isCustomDirectory)
            assertTrue(status.isInternalFallbackActive)

            customPath = null
            val fallbackSnapshot = resolver.resolveForNewDownload()
            assertEquals(internalDefault.absolutePath, fallbackSnapshot.directoryPath)
            assertFalse(fallbackSnapshot.isCustomDirectory)
            status = resolver.observeDownloadDirectoryStatus().first()
            assertFalse(status.isCustomDirectory)
            assertTrue(status.isInternalFallbackActive)
            assertNull(status.fallbackReason)

            internalFallback = false
            val externalSnapshot = resolver.resolveForNewDownload()
            assertEquals(externalDefault.absolutePath, externalSnapshot.directoryPath)
        }

    @Test
    fun desktop_download_writes_into_the_active_custom_directory() =
        runBlocking {
            val defaultDir = File(root, "default").apply { mkdirs() }
            val customDir = File(root, "custom").apply { mkdirs() }
            val resolver =
                DefaultDownloadTargetResolver(
                    defaultDirProvider = { defaultDir.absolutePath },
                    customDirProvider = { customDir.absolutePath },
                )
            val downloader =
                DesktopDownloader(
                    files = FakeFileLocations(defaultDir),
                    tokenStore = FakeTokenStore(),
                    digestVerifier = StreamDigestVerifier,
                    targetResolver = resolver,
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

            assertTrue(File(customDir, fileName).exists(), "custom writable directory must receive the download")
            assertFalse(File(defaultDir, fileName).exists(), "default directory must stay unused")
        }

    @Test
    fun tweaks_repository_persists_and_resets_the_custom_download_directory() =
        runBlocking {
            val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val ksafe = KSafe(fileName = "download_settings_prefs", baseDir = root)
            val dataStore =
                PreferenceDataStoreFactory.create(
                    scope = dataStoreScope,
                    produceFile = { File(root, "download_settings.preferences_pb") },
                )
            try {
                val tweaks = TweaksRepositoryImpl(ksafe = ksafe, legacyDataStore = dataStore)
                val customPath = File(root, "custom-tweaks").absolutePath
                assertNull(tweaks.getCustomDownloadDirectoryValue())

                tweaks.setCustomDownloadDirectory("  $customPath  ")
                assertEquals(customPath, tweaks.getCustomDownloadDirectoryValue())
                assertEquals(customPath, tweaks.getCustomDownloadDirectory().first())

                tweaks.resetDownloadDirectoryToDefault()
                assertNull(tweaks.getCustomDownloadDirectoryValue())
                assertNull(tweaks.getCustomDownloadDirectory().first())
            } finally {
                dataStoreScope.cancel()
                ksafe.close()
            }
        }

    @Test
    fun the_archive_folder_and_the_download_folder_never_change_each_other() =
        runBlocking {
            val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val ksafe = KSafe(fileName = "separate_folders_prefs", baseDir = root)
            val dataStore =
                PreferenceDataStoreFactory.create(
                    scope = dataStoreScope,
                    produceFile = { File(root, "separate_folders.preferences_pb") },
                )
            try {
                val archives = File(root, "archives").absolutePath
                val downloads = File(root, "downloads").absolutePath
                // The key the archive folder already uses on main.
                ksafe.put("custom_download_directory", archives)

                val tweaks = TweaksRepositoryImpl(ksafe = ksafe, legacyDataStore = dataStore)
                assertEquals(archives, tweaks.getDownloadDirectory().first())
                assertNull(tweaks.getCustomDownloadDirectoryValue(), "an archive folder must not move the downloads")

                tweaks.setCustomDownloadDirectory(downloads)
                assertEquals(archives, tweaks.getDownloadDirectory().first())
                assertEquals(downloads, tweaks.getCustomDownloadDirectoryValue())

                tweaks.setDownloadDirectory(null)
                assertNull(tweaks.getDownloadDirectory().first())
                assertEquals(downloads, tweaks.getCustomDownloadDirectoryValue())

                tweaks.setDownloadDirectory(archives)
                tweaks.resetDownloadDirectoryToDefault()
                assertEquals(archives, tweaks.getDownloadDirectory().first())
                assertNull(tweaks.getCustomDownloadDirectoryValue())
            } finally {
                dataStoreScope.cancel()
                ksafe.close()
            }
        }

    @Test
    fun tweaks_repository_plaintext_internal_fallback_roundtrips_and_syncs_provider() =
        runBlocking {
            val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val ksafe = KSafe(fileName = "download_fallback_prefs", baseDir = root)
            val dataStore =
                PreferenceDataStoreFactory.create(
                    scope = dataStoreScope,
                    produceFile = { File(root, "download_fallback.preferences_pb") },
                )
            var providerFallback = false
            val provider =
                object : FileLocationsProvider {
                    override fun appDownloadsDir(): String = File(root, "app").absolutePath

                    override fun userDownloadsDir(): String = File(root, "user").absolutePath

                    override fun isInternalDownloadFallbackActive(): Boolean = providerFallback

                    override fun setInternalDownloadFallbackActive(active: Boolean) {
                        providerFallback = active
                    }

                    override fun setExecutableIfNeeded(path: String) = Unit

                    override fun getCacheSizeBytes(): Long = 0L

                    override fun clearCacheFiles(): Boolean = true
                }
            try {
                val tweaks =
                    TweaksRepositoryImpl(
                        ksafe = ksafe,
                        legacyDataStore = dataStore,
                        fileLocationsProvider = provider,
                    )
                assertFalse(tweaks.getInternalDownloadFallbackActive().first())

                tweaks.setInternalDownloadFallbackActive(true)
                assertTrue(tweaks.getInternalDownloadFallbackActive().first())
                assertTrue(providerFallback)
                assertTrue(
                    ksafe.getDirect("download_internal_fallback_active", false),
                    "the fallback flag must stay readable as plaintext",
                )

                val reopened =
                    TweaksRepositoryImpl(
                        ksafe = ksafe,
                        legacyDataStore = dataStore,
                        fileLocationsProvider = provider,
                    )
                assertTrue(reopened.getInternalDownloadFallbackActive().first())

                reopened.setInternalDownloadFallbackActive(false)
                assertFalse(reopened.getInternalDownloadFallbackActive().first())
                assertFalse(providerFallback)
                assertFalse(ksafe.getDirect("download_internal_fallback_active", false))
            } finally {
                dataStoreScope.cancel()
                ksafe.close()
            }
        }

    @Test
    fun tweaks_repository_clamps_and_persists_max_concurrent_requests_between_1_and_32() =
        runBlocking {
            val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val ksafe = KSafe(fileName = "concurrency_settings_prefs", baseDir = root)
            val dataStore =
                PreferenceDataStoreFactory.create(
                    scope = dataStoreScope,
                    produceFile = { File(root, "concurrency_settings.preferences_pb") },
                )
            try {
                val tweaks = TweaksRepositoryImpl(ksafe = ksafe, legacyDataStore = dataStore)
                assertEquals(12, tweaks.getMaxConcurrentRequests().first())

                tweaks.setMaxConcurrentRequests(0)
                assertEquals(1, tweaks.getMaxConcurrentRequests().first())

                tweaks.setMaxConcurrentRequests(99)
                assertEquals(32, tweaks.getMaxConcurrentRequests().first())

                tweaks.setMaxConcurrentRequests(18)
                assertEquals(18, tweaks.getMaxConcurrentRequests().first())
            } finally {
                dataStoreScope.cancel()
                ksafe.close()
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
}
