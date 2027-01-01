package zed.rainxch.core.data.services

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.download.AtomicFileFinalizer
import zed.rainxch.core.data.download.DefaultDownloadTargetResolver
import zed.rainxch.core.data.download.DownloadFailureException
import zed.rainxch.core.data.download.DownloadFileKeyLock
import zed.rainxch.core.data.download.DownloadStoragePreflight
import zed.rainxch.core.data.download.NoOpActiveTransferTracker
import zed.rainxch.core.data.download.NoOpDownloadStoragePreflight
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.MonotonicClock
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.DownloadTargetResolver
import zed.rainxch.core.domain.network.DownloadTargetSnapshot
import zed.rainxch.core.domain.network.TargetDirectoryStatus
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.system.FileLocationsProvider
import zed.rainxch.core.domain.utils.AssetFileName
import java.io.File
import java.nio.file.Files

@Suppress("LongParameterList")
class DesktopDownloader(
    private val files: FileLocationsProvider,
    tokenStore: TokenStore,
    digestVerifier: DigestVerifier,
    hostTokenRepository: HostTokenRepository? = null,
    gateway: NetworkGateway? = null,
    monotonicClock: MonotonicClock? = null,
    diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
    fileKeyLock: DownloadFileKeyLock = DownloadFileKeyLock(diagnosticReporter),
    shutdownFlushRegistry: DesktopShutdownFlushRegistry? = null,
    private val targetResolver: DownloadTargetResolver? = null,
    storagePreflight: DownloadStoragePreflight = NoOpDownloadStoragePreflight,
    atomicFileFinalizer: AtomicFileFinalizer = AtomicFileFinalizer(diagnosticReporter),
    proxyConfigFlow: StateFlow<ProxyConfig?>? = null,
    proxyConfigProvider: () -> ProxyConfig = {
        ProxyManager.currentConfig(ProxyScope.DOWNLOAD)
    },
    downloadClientFactory: ((ProxyConfig) -> OkHttpClient)? = null,
    private val pickedArchivesDir: suspend () -> String? = { null },
) : BaseOkHttpDownloader(
        tokenStore = tokenStore,
        digestVerifier = digestVerifier,
        hostTokenRepository = hostTokenRepository,
        gateway = gateway,
        monotonicClock = monotonicClock,
        diagnosticReporter = diagnosticReporter,
        fileKeyLock = fileKeyLock,
        activeTransferTracker = shutdownFlushRegistry ?: NoOpActiveTransferTracker,
        storagePreflight = storagePreflight,
        atomicFileFinalizer = atomicFileFinalizer,
        proxyConfigFlow = proxyConfigFlow,
        proxyConfigProvider = proxyConfigProvider,
        downloadClientFactory = downloadClientFactory,
    ) {
    private val archiveMoveLock = Mutex()

    override suspend fun resolveAttemptTargetDir(
        targetDirSnapshot: String?,
        downloadId: String,
    ): ResolvedDownloadTarget {
        val snapshot =
            when {
                targetDirSnapshot != null -> {
                    DownloadTargetSnapshot(
                        directoryPath = targetDirSnapshot,
                        isCustomDirectory = targetDirSnapshot != files.userDownloadsDir(),
                    )
                }

                targetResolver != null -> {
                    targetResolver.resolveForNewDownload()
                }

                else -> {
                    val dir = File(files.userDownloadsDir())
                    if (!dir.exists()) dir.mkdirs()
                    return ResolvedDownloadTarget(dir = dir)
                }
            }
        val status =
            targetResolver?.verifyWritable(snapshot)
                ?: DefaultDownloadTargetResolver.defaultDirectoryProbe(File(snapshot.directoryPath))
        if (status is TargetDirectoryStatus.Unavailable) {
            reportTargetUnavailable(downloadId, snapshot, status.reason)
            throw DownloadFailureException(
                failureCode = FailureCode.InsufficientStorage,
                targetDirectoryUnavailable = true,
                message = "Download target directory unavailable (${snapshot.directoryPath}): ${status.reason}",
            )
        }
        return ResolvedDownloadTarget(dir = File(snapshot.directoryPath))
    }

    override fun defaultDownloadDirectories(): List<File> =
        listOf(
            File(files.userDownloadsDir()),
            File(files.internalDownloadsDir()),
        ).distinctBy { it.absolutePath }

    override fun candidateDownloadDirectories(targetDirSnapshot: String?): List<File> =
        listOf(File(targetDirSnapshot ?: files.userDownloadsDir()))

    override fun defaultSaveDirectory(): File = File(files.userDownloadsDir())

    override suspend fun moveToArchivesDir(
        filePath: String,
        originalName: String,
    ): String =
        withContext(Dispatchers.IO) {
            val dir = File(files.archivesDir(pickedArchivesDir()))
            if (!dir.exists()) dir.mkdirs()
            // Different repo-scoped downloads can share a release name once saved.
            archiveMoveLock.withLock {
                val target =
                    generateSequence(0) { it + 1 }
                        .map { copy -> File(dir, AssetFileName.readable(originalName, copy)) }
                        .first { !it.exists() }
                Files.move(File(filePath).toPath(), target.toPath())
                target.absolutePath
            }
        }
}
