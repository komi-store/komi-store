package zed.rainxch.core.data.services

import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.download.AssetSourceRefetcher
import zed.rainxch.core.data.download.FilesInUse
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.smart_detect.MatchingPreview
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import zed.rainxch.core.domain.system.MultiSourceDownloader
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PendingInstallNotice
import zed.rainxch.core.domain.system.PendingInstallNotifier
import zed.rainxch.core.domain.system.SystemInstallSerializer
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class DownloadLifecycleTest {
    private val dir = createTempDirectory("komi-lifecycle").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun a_handed_off_install_whose_file_is_gone_downloads_again() =
        runBlocking {
            val source = FileWritingSource(dir)
            val orchestrator = orchestrator(source)

            val firstId = orchestrator.enqueue(spec())
            awaitStage(orchestrator, DownloadStage.AwaitingInstall)
            orchestrator.installPending(PACKAGE)
            val handedOff = orchestrator.downloads.value.getValue(PACKAGE)
            assertEquals(DownloadStage.Completed, handedOff.stage)

            File(handedOff.filePath!!).delete()
            val secondId = orchestrator.enqueue(spec())

            assertNotEquals(firstId, secondId)
            awaitStage(orchestrator, DownloadStage.AwaitingInstall)
            assertEquals(2, source.calls)
        }

    @Test
    fun pause_keeps_the_download_and_resume_finishes_it() =
        runBlocking {
            val source = FileWritingSource(dir).apply { gate = CompletableDeferred() }
            val orchestrator = orchestrator(source)

            orchestrator.enqueue(spec())
            awaitStage(orchestrator, DownloadStage.Downloading)
            orchestrator.cancel(PACKAGE)
            assertEquals(DownloadStage.Paused, orchestrator.downloads.value[PACKAGE]?.stage)

            source.gate = null
            orchestrator.resume(PACKAGE)
            awaitStage(orchestrator, DownloadStage.AwaitingInstall)
            assertEquals(2, source.calls)
        }

    @Test
    fun pausing_one_download_leaves_another_one_for_the_same_file_running() =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val source = FileWritingSource(dir).also { it.gate = gate }
            val orchestrator = orchestrator(source)

            orchestrator.enqueue(spec())
            orchestrator.enqueue(spec().copy(packageName = OTHER_PACKAGE))
            withTimeout(AWAIT_MS) {
                orchestrator.downloads.first { state ->
                    state.size == 2 && state.values.all { it.stage == DownloadStage.Downloading }
                }
            }
            orchestrator.cancel(PACKAGE)
            gate.complete(Unit)

            withTimeout(AWAIT_MS) {
                orchestrator.downloads.first { it[OTHER_PACKAGE]?.stage == DownloadStage.AwaitingInstall }
            }
            assertEquals(DownloadStage.Paused, orchestrator.downloads.value[PACKAGE]?.stage)
        }

    @Test
    fun a_chunked_response_can_show_progress_from_the_release_size() =
        runBlocking {
            val entry = snapshot(4L, DownloadProgress(1L, null, null))
            assertEquals(25, entry.progressPercent)
            assertEquals(4L, entry.totalBytes)
            assertEquals(1L, entry.bytesDownloaded)
        }

    @Test
    fun an_estimate_cannot_signal_completion_or_override_the_server() =
        runBlocking {
            val atEstimate = snapshot(4L, DownloadProgress(4L, null, null))
            assertEquals(99, atEstimate.progressPercent)
            assertEquals(DownloadStage.Downloading, atEstimate.stage)
            val known = snapshot(8L, DownloadProgress(1L, 4L, 25))
            assertEquals(25, known.progressPercent)
            assertEquals(4L, known.totalBytes)
        }

    @Test
    fun missing_or_outgrown_release_sizes_keep_progress_indeterminate() =
        runBlocking {
            for (size in listOf(-1L, 0L, 1L)) {
                val entry = snapshot(size, DownloadProgress(2L, null, null))
                assertNull(entry.progressPercent)
                assertNull(entry.totalBytes)
                assertEquals(2L, entry.bytesDownloaded)
            }
        }

    @Test
    fun a_download_that_waits_for_its_turn_shows_as_queued() =
        runBlocking {
            assertEquals(DownloadStage.Queued, snapshot(4L, DownloadProgress(1L, 4L, null, isQueued = true)).stage)
        }

    private suspend fun CoroutineScope.snapshot(
        assetSize: Long,
        progress: DownloadProgress,
    ): OrchestratedDownload {
        val gate = CompletableDeferred<Unit>()
        val source = FileWritingSource(dir, progress).also { it.gate = gate }
        val orchestrator = orchestrator(source)
        val request = spec()
        orchestrator.enqueue(request.copy(asset = request.asset.copy(size = assetSize)))
        val entry =
            try {
                withTimeout(AWAIT_MS) {
                    orchestrator.downloads.first { it[PACKAGE]?.bytesDownloaded == progress.bytesDownloaded }.getValue(PACKAGE)
                }
            } finally {
                gate.complete(Unit)
            }
        awaitStage(orchestrator, DownloadStage.AwaitingInstall)
        assertEquals(
            100,
            orchestrator.downloads.value
                .getValue(PACKAGE)
                .progressPercent,
        )
        return entry
    }

    @Test
    fun cancelling_a_finished_download_removes_it_instead_of_pausing_it() =
        runBlocking {
            val orchestrator = orchestrator(FileWritingSource(dir))

            orchestrator.enqueue(spec())
            awaitStage(orchestrator, DownloadStage.AwaitingInstall)
            orchestrator.cancel(PACKAGE)

            assertNull(orchestrator.downloads.value[PACKAGE])
        }

    @Test
    fun the_waiting_file_of_a_new_app_is_kept_until_the_download_is_cancelled() =
        withFilesInUse { filesInUse ->
            val orchestrator = orchestrator(FileWritingSource(dir), filesInUse)

            orchestrator.enqueue(spec())
            awaitStage(orchestrator, DownloadStage.AwaitingInstall)
            orchestrator.dismiss(PACKAGE)
            assertEquals(setOf(FILE_NAME), filesInUse.names())

            orchestrator.enqueue(spec())
            awaitStage(orchestrator, DownloadStage.AwaitingInstall)
            orchestrator.cancel(PACKAGE)
            assertEquals(emptySet(), filesInUse.names())
        }

    @Test
    fun a_file_handed_to_another_installer_is_kept_after_its_entry_is_gone() =
        withFilesInUse { filesInUse ->
            val orchestrator = orchestrator(FileWritingSource(dir), filesInUse)

            orchestrator.enqueue(spec().copy(installPolicy = InstallPolicy.ExternalHandoff))
            awaitStage(orchestrator, DownloadStage.AwaitingInstall)
            orchestrator.dismiss(PACKAGE)

            assertEquals(setOf(FILE_NAME), filesInUse.names())
        }

    private fun withFilesInUse(block: suspend CoroutineScope.(FilesInUse) -> Unit) =
        runBlocking {
            val ksafe = KSafe(fileName = "files_in_use", baseDir = dir)
            try {
                block(FilesInUse(ksafe))
            } finally {
                ksafe.close()
            }
        }

    @Test
    fun delete_task_removes_a_finished_file() =
        runBlocking {
            val orchestrator = orchestrator(FileWritingSource(dir))

            orchestrator.enqueue(spec())
            awaitStage(orchestrator, DownloadStage.AwaitingInstall)
            val path =
                orchestrator.downloads.value
                    .getValue(PACKAGE)
                    .filePath!!
            orchestrator.discard(PACKAGE)

            assertNull(orchestrator.downloads.value[PACKAGE])
            assertFalse(File(path).exists())
        }

    @Test
    fun retry_finishes_a_failed_download_and_keeps_its_release() =
        runBlocking {
            val source = FileWritingSource(dir).apply { failNext = true }
            val orchestrator = orchestrator(source)

            orchestrator.enqueue(spec())
            awaitStage(orchestrator, DownloadStage.Failed)
            orchestrator.retry(PACKAGE)
            awaitStage(orchestrator, DownloadStage.AwaitingInstall)

            assertEquals(RELEASE_ID, orchestrator.downloads.value[PACKAGE]?.releaseId)
            assertEquals(2, source.calls)
        }

    private fun CoroutineScope.orchestrator(
        source: FileWritingSource,
        filesInUse: FilesInUse? = null,
    ) = DefaultDownloadOrchestrator(
        downloader = DirDownloader(dir, source),
        multiSourceDownloader = source,
        assetSourceRefetcher = StubAssetSourceRefetcher,
        digestVerifier = UnusedVerifier,
        installer = HandOffInstaller,
        installedAppsRepository = FakeInstalledAppsRepository(),
        pendingInstallNotifier = StubNotifier,
        appScope = this,
        systemInstallSerializer = StubInstallSerializer,
        tokenStore = FakeTokenStore(),
        filesInUse = filesInUse,
    )

    private suspend fun awaitStage(
        orchestrator: DefaultDownloadOrchestrator,
        stage: DownloadStage,
    ) {
        withTimeout(AWAIT_MS) {
            orchestrator.downloads.first { it[PACKAGE]?.stage == stage }
        }
    }

    private fun spec() =
        DownloadSpec(
            packageName = PACKAGE,
            repoOwner = "TeamNewPipe",
            repoName = "NewPipe",
            asset =
                GithubAsset(
                    id = 7L,
                    name = "NewPipe_v0.29.1.apk",
                    contentType = "application/vnd.android.package-archive",
                    size = 4L,
                    downloadUrl =
                        "https://github.com/TeamNewPipe/NewPipe/releases/download/v0.29.1/NewPipe_v0.29.1.apk",
                ),
            displayAppName = "NewPipe",
            installPolicy = InstallPolicy.InstallWhileForeground,
            releaseTag = "v0.29.1",
            releaseId = RELEASE_ID,
        )

    private class FileWritingSource(
        private val dir: File,
        private val progress: DownloadProgress = DownloadProgress(bytesDownloaded = 1L, totalBytes = 4L, percent = 25),
    ) : MultiSourceDownloader {
        var calls = 0
        var gate: CompletableDeferred<Unit>? = null
        var failNext = false

        override fun download(
            githubUrl: String,
            suggestedFileName: String?,
            identity: AssetIdentity?,
        ): Flow<DownloadProgress> =
            flow {
                calls++
                if (failNext) {
                    failNext = false
                    throw java.io.IOException("network dropped")
                }
                gate?.let { held ->
                    emit(progress)
                    held.await()
                }
                File(dir, suggestedFileName!!).writeBytes(byteArrayOf(1, 2, 3, 4))
                emit(DownloadProgress(bytesDownloaded = 4L, totalBytes = 4L, percent = 100))
            }
    }

    private class DirDownloader(
        private val dir: File,
        private val source: FileWritingSource,
    ) : Downloader {
        override fun download(
            url: String,
            suggestedFileName: String?,
            bypassMirror: Boolean,
            identity: AssetIdentity?,
        ): Flow<DownloadProgress> = throw java.io.IOException("no fallback source in this test")

        override suspend fun saveToFile(
            url: String,
            suggestedFileName: String?,
        ): String = error("unused")

        override suspend fun getDownloadedFilePath(fileName: String): String? = File(dir, fileName).takeIf { it.exists() }?.absolutePath

        // Like the real one, it ends every transfer with this name.
        override suspend fun cancelDownload(fileName: String): Boolean =
            source.gate?.completeExceptionally(java.io.IOException("Download cancelled")) == true

        override suspend fun discardPartial(fileName: String): Boolean = true

        override suspend fun reclaimOrphanedPartials(claimedNames: Set<String>): Int = 0
    }

    private object UnusedVerifier : DigestVerifier {
        override suspend fun verify(
            filePath: String,
            expectedDigest: String,
        ): String? = error("an asset without a digest is not verified")

        override suspend fun computeSha256(filePath: String): String? = null
    }

    private object HandOffInstaller : Installer {
        override suspend fun isSupported(extOrMime: String): Boolean = true

        override suspend fun ensurePermissionsOrThrow(extOrMime: String) = Unit

        override suspend fun install(
            filePath: String,
            extOrMime: String,
            allowUserActionPrompt: Boolean,
        ): InstallOutcome = InstallOutcome.DELEGATED_TO_SYSTEM

        override fun uninstall(packageName: String) = Unit

        override fun isAssetInstallable(assetName: String): Boolean = true

        override fun choosePrimaryAsset(assets: List<GithubAsset>): GithubAsset? = null

        override fun detectSystemArchitecture(): SystemArchitecture = SystemArchitecture.UNKNOWN

        override fun isObtainiumInstalled(): Boolean = false

        override fun openInObtainium(
            repoUrl: String,
            onOpenInstaller: () -> Unit,
        ) = Unit

        override fun isAppManagerInstalled(): Boolean = false

        override fun openInAppManager(
            filePath: String,
            onOpenInstaller: () -> Unit,
        ) = Unit

        override fun getApkInfoExtractor(): InstallerInfoExtractor = NoOpExtractor

        override fun openApp(packageName: String): Boolean = false

        override fun openWithExternalInstaller(filePath: String) = Unit
    }

    private object NoOpExtractor : InstallerInfoExtractor {
        override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo? = null
    }

    private object StubNotifier : PendingInstallNotifier {
        override fun notifyPending(notice: PendingInstallNotice) = Unit

        override fun clearPending(packageName: String) = Unit
    }

    private object StubInstallSerializer : SystemInstallSerializer {
        override suspend fun awaitFreeAndMarkPending(
            packageName: String,
            timeoutMs: Long,
        ) = Unit

        override fun markCompleted(packageName: String) = Unit

        override fun onAppResumed() = Unit
    }

    private object StubAssetSourceRefetcher : AssetSourceRefetcher {
        override suspend fun refetch(spec: DownloadSpec): DownloadSpec? = null
    }

    private companion object {
        const val PACKAGE = "org.schabi.newpipe"
        const val FILE_NAME = "teamnewpipe_newpipe_newpipe_v0.29.1.apk"
        const val OTHER_PACKAGE = "org.schabi.newpipe.debug"
        const val AWAIT_MS = 10_000L
        const val RELEASE_ID = 99L
    }
}
