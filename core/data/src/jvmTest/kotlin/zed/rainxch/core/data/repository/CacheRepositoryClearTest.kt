package zed.rainxch.core.data.repository

import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.download.CustomFolderDownloads
import zed.rainxch.core.data.download.DownloadFileKeyLock
import zed.rainxch.core.data.download.FilesInUse
import zed.rainxch.core.data.download.PartialNaming
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.inMemoryDatabase
import zed.rainxch.core.data.services.DesktopFileLocationsProvider
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.OrchestratedDownload
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

private const val START_MS = 1_000_000L

class CacheRepositoryClearTest {
    @Test
    fun clear_deletes_finished_installers_and_the_size_matches() =
        withFixture {
            val installer = file(downloads, "owner_repo_app.exe", size = 100)
            val leftover = file(downloads, PartialNaming.part("owner_repo_old.exe"), size = 20)
            val old = file(appDownloads, "owner_repo_older.exe", size = 3)

            assertEquals(123L, repository().observeCacheSize().first())
            assertTrue(repository().clearCache())

            assertFalse(installer.exists())
            assertFalse(leftover.exists())
            assertFalse(old.exists())
            assertEquals(0L, repository().observeCacheSize().first())
        }

    @Test
    fun clear_keeps_what_is_downloading_or_waiting_to_be_installed() =
        withFixture {
            val waiting = file(downloads, "owner_repo_waiting.apk")
            db.installedAppDao.insertApp(testApp().copy(pendingInstallFilePath = waiting.absolutePath))
            val paused = file(downloads, PartialNaming.part("owner_repo_paused.exe"))
            val pausedMeta = file(downloads, PartialNaming.meta("owner_repo_paused.exe"))
            val ready = file(downloads, "owner_repo_ready.exe")
            val done = file(downloads, "owner_repo_done.exe")
            orchestrator.downloads.value =
                listOf(
                    download("paused.exe", DownloadStage.Paused),
                    download("ready.exe", DownloadStage.AwaitingInstall, ready),
                    download("done.exe", DownloadStage.Completed, done),
                ).associateBy { it.packageName }
            val running = file(downloads, PartialNaming.part("owner_repo_running.exe"))

            fileKeyLock.withFileKeyLock(DownloadFileKeyLock.fileKey(downloads, "owner_repo_running.exe")) {
                assertEquals(done.length(), repository().observeCacheSize().first())
                assertTrue(repository().clearCache())
            }

            listOf(waiting, paused, pausedMeta, ready, running).forEach { assertTrue(it.exists(), it.name) }
            assertFalse(done.exists())
        }

    @Test
    fun clear_deletes_only_komis_own_files_in_a_custom_folder() =
        withFixture {
            val ownFile = file(customFolder, "holiday.mp4", size = 500)
            val installer = file(customFolder, "owner_repo_app.exe", size = 40)
            customFolderDownloads.add(installer)

            assertEquals(40L, repository().observeCacheSize().first())
            assertTrue(repository().clearCache())

            assertTrue(ownFile.exists())
            assertFalse(installer.exists())
            assertEquals(emptyList(), customFolderDownloads.paths())
        }

    @Test
    fun clear_keeps_the_users_files_inside_komis_own_folder() =
        withFixture {
            val pickedFolder = File(downloads, "Work").apply { mkdirs() }
            val ownFiles =
                listOf(
                    file(pickedFolder, "holiday.mp4", size = 500),
                    file(File(downloads, "Unpacked").apply { mkdirs() }, "app_data_file.db", size = 60),
                    file(downloads, "notes.txt", size = 7),
                    file(downloads, "tax_return_2026.pdf", size = 9),
                )
            val installer = file(pickedFolder, "owner_repo_app.exe", size = 40)
            customFolderDownloads.add(installer)

            assertEquals(40L, repository().observeCacheSize().first())
            assertTrue(repository().clearCache())

            ownFiles.forEach { assertTrue(it.exists(), it.name) }
            assertFalse(installer.exists())
        }

    @Test
    fun clear_keeps_an_update_that_the_background_worker_is_still_checking() =
        withFixture {
            val update = file(downloads, "owner_repo_update.apk", size = 30)

            filesInUse.whileBusy(update.name) {
                assertEquals(0L, repository().observeCacheSize().first())
                assertTrue(repository().clearCache())
            }

            assertTrue(update.exists())
            assertEquals(30L, repository().observeCacheSize().first())
        }

    @Test
    fun clear_keeps_a_waiting_file_that_only_the_saved_list_knows() =
        withFixture {
            val newApp = file(downloads, "owner_repo_new.apk")
            val handedOff = file(downloads, "owner_repo_other.apk")
            filesInUse.keep(newApp.absolutePath, FilesInUse.READY_TO_INSTALL)
            filesInUse.keep(handedOff.absolutePath, FilesInUse.HANDED_TO_ANOTHER_INSTALLER)

            assertTrue(repository(filesInUse = afterRestart(later = 1.hours)).clearCache())
            assertTrue(newApp.exists())
            assertTrue(handedOff.exists())

            assertTrue(repository(filesInUse = afterRestart(later = 2.days)).clearCache())
            assertTrue(newApp.exists())
            assertFalse(handedOff.exists())

            filesInUse.release(newApp.absolutePath)
            assertTrue(repository(filesInUse = afterRestart(later = 2.days)).clearCache())
            assertFalse(newApp.exists())
        }

    @Test
    fun clear_deletes_nothing_while_the_library_is_only_temporary() =
        withFixture {
            val waiting = file(downloads, "owner_repo_waiting.apk", size = 90)

            assertEquals(0L, repository(isLibraryTemporary = true).observeCacheSize().first())
            assertFailsWith<IllegalStateException> { repository(isLibraryTemporary = true).clearCache() }
            assertTrue(waiting.exists())

            assertTrue(repository().clearCache())
            assertFalse(waiting.exists())
        }

    @Test
    fun one_locked_file_does_not_stop_clear() =
        withFixture {
            val files = listOf("owner_repo_a.exe", "owner_repo_b.exe", "owner_repo_c.exe").map { file(downloads, it, size = 10) }
            val repository = repository(deleteFile = { it.name != "owner_repo_b.exe" && it.delete() })

            assertFalse(repository.clearCache())

            assertEquals(listOf(false, true, false), files.map { it.exists() })
            assertEquals(10L, repository.observeCacheSize().first())
        }

    private fun withFixture(block: suspend Fixture.() -> Unit) =
        runBlocking {
            val fixture = Fixture(Files.createTempDirectory("komi-clear").toFile())
            try {
                fixture.block()
            } finally {
                fixture.close()
            }
        }

    private class Fixture(
        private val root: File,
    ) {
        val downloads = File(root, "downloads").apply { mkdirs() }
        val appDownloads = File(root, "app-downloads").apply { mkdirs() }
        val customFolder = File(root, "custom").apply { mkdirs() }
        val db = inMemoryDatabase()
        val orchestrator = FakeOrchestrator()
        val fileKeyLock = DownloadFileKeyLock()
        private val ksafe = KSafe(fileName = "clear_prefs", baseDir = root)
        private val files =
            DesktopFileLocationsProvider(
                platform = Platform.WINDOWS,
                appDownloadsDirOverride = appDownloads,
                userDownloadsDirOverride = downloads,
                tempCacheDirOverride = File(root, "temp"),
            )
        val customFolderDownloads = CustomFolderDownloads(ksafe, files)
        val filesInUse = afterRestart(later = Duration.ZERO)

        fun afterRestart(later: Duration) = FilesInUse(ksafe, nowMs = { START_MS + later.inWholeMilliseconds })

        fun repository(
            filesInUse: FilesInUse = this.filesInUse,
            isLibraryTemporary: Boolean = false,
            deleteFile: (File) -> Boolean = { it.delete() },
        ) = CacheRepositoryImpl(
            logger = NoopLogger,
            fileLocationsProvider = files,
            cacheManager = CacheManager(db.cacheDao),
            installedAppsDao = db.installedAppDao,
            downloadOrchestrator = orchestrator,
            fileKeyLock = fileKeyLock,
            customFolderDownloads = customFolderDownloads,
            filesInUse = filesInUse,
            isLibraryTemporary = { isLibraryTemporary },
            deleteFile = deleteFile,
        )

        fun file(
            dir: File,
            name: String,
            size: Int = 8,
        ): File = File(dir, name).apply { writeBytes(ByteArray(size)) }

        fun download(
            assetName: String,
            stage: DownloadStage,
            file: File? = null,
        ): OrchestratedDownload =
            OrchestratedDownload(
                id = assetName,
                packageName = assetName,
                repoOwner = "owner",
                repoName = "repo",
                displayAppName = "App",
                assetName = assetName,
                assetSize = 8L,
                downloadUrl = "https://example.test/$assetName",
                releaseTag = "v1",
                filePath = file?.absolutePath,
                installPolicy = InstallPolicy.DeferUntilUserAction,
                stage = stage,
                progressPercent = null,
            )

        fun close() {
            db.close()
            ksafe.close()
            root.deleteRecursively()
        }
    }

    private class FakeOrchestrator : DownloadOrchestrator {
        override val downloads = MutableStateFlow<Map<String, OrchestratedDownload>>(emptyMap())

        override fun observe(packageName: String): Flow<OrchestratedDownload?> = MutableStateFlow(null)

        override suspend fun enqueue(spec: DownloadSpec): String = spec.packageName

        override suspend fun downgradeToDeferred(packageName: String) = Unit

        override suspend fun cancel(packageName: String) = Unit

        override suspend fun resume(packageName: String) = Unit

        override suspend fun retry(packageName: String) = Unit

        override suspend fun discard(packageName: String) = Unit

        override suspend fun installPending(packageName: String): InstallOutcome? = null

        override fun dismiss(packageName: String) = Unit
    }
}
