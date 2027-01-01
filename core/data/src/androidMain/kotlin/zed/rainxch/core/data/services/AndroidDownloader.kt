package zed.rainxch.core.data.services

import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.download.AtomicFileFinalizer
import zed.rainxch.core.data.download.DefaultDownloadTargetResolver
import zed.rainxch.core.data.download.DownloadDirectoryFallback
import zed.rainxch.core.data.download.DownloadDirectoryFallbackKinds
import zed.rainxch.core.data.download.DownloadDirectorySupport
import zed.rainxch.core.data.download.DownloadFailureException
import zed.rainxch.core.data.download.DownloadFileKeyLock
import zed.rainxch.core.data.download.DownloadStoragePreflight
import zed.rainxch.core.data.download.NoOpDownloadStoragePreflight
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.MonotonicClock
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.DownloadTargetResolver
import zed.rainxch.core.domain.network.DownloadTargetSnapshot
import zed.rainxch.core.domain.network.TargetDirectoryStatus
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.system.FileLocationsProvider
import java.io.File

@Suppress("LongParameterList", "ReturnCount")
class AndroidDownloader(
    private val files: FileLocationsProvider,
    tokenStore: TokenStore,
    digestVerifier: DigestVerifier,
    hostTokenRepository: HostTokenRepository? = null,
    gateway: NetworkGateway? = null,
    monotonicClock: MonotonicClock? = null,
    diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
    fileKeyLock: DownloadFileKeyLock = DownloadFileKeyLock(diagnosticReporter),
    private val targetResolver: DownloadTargetResolver? = null,
    storagePreflight: DownloadStoragePreflight = NoOpDownloadStoragePreflight,
    atomicFileFinalizer: AtomicFileFinalizer = AtomicFileFinalizer(diagnosticReporter),
    proxyConfigFlow: StateFlow<ProxyConfig?>? = null,
    proxyConfigProvider: () -> ProxyConfig = {
        ProxyManager.currentConfig(ProxyScope.DOWNLOAD)
    },
    downloadClientFactory: ((ProxyConfig) -> OkHttpClient)? = null,
) : BaseOkHttpDownloader(
        tokenStore = tokenStore,
        digestVerifier = digestVerifier,
        hostTokenRepository = hostTokenRepository,
        gateway = gateway,
        monotonicClock = monotonicClock,
        diagnosticReporter = diagnosticReporter,
        fileKeyLock = fileKeyLock,
        storagePreflight = storagePreflight,
        atomicFileFinalizer = atomicFileFinalizer,
        proxyConfigFlow = proxyConfigFlow,
        proxyConfigProvider = proxyConfigProvider,
        downloadClientFactory = downloadClientFactory,
    ) {
    override val fallbackExtension: String = ".apk"

    private val directoryFallback =
        object : DownloadDirectoryFallback {
            override fun resolveDefaultDirectory(): File = File(files.appDownloadsDir())

            override fun internalDirectory(): File = File(files.internalDownloadsDir())

            override fun isInternalFallbackActive(): Boolean = files.isInternalDownloadFallbackActive()

            override fun activateInternalFallback() {
                files.activateInternalDownloadFallback()
            }
        }

    override suspend fun resolveAttemptTargetDir(
        targetDirSnapshot: String?,
        downloadId: String,
    ): ResolvedDownloadTarget {
        val snapshot =
            when {
                targetDirSnapshot != null -> {
                    DownloadTargetSnapshot(
                        directoryPath = targetDirSnapshot,
                        isCustomDirectory = !isDefaultDownloadPath(targetDirSnapshot),
                    )
                }

                targetResolver != null -> {
                    targetResolver.resolveForNewDownload()
                }

                else -> {
                    DownloadTargetSnapshot(
                        directoryPath = files.appDownloadsDir(),
                        isCustomDirectory = false,
                    )
                }
            }

        if (!snapshot.isCustomDirectory || isDefaultDownloadPath(snapshot.directoryPath)) {
            return ResolvedDownloadTarget(
                dir = resolveDefaultTargetDir(downloadId),
                isDefault = true,
                directoryFallback = directoryFallback,
            )
        }

        val status =
            targetResolver?.verifyWritable(snapshot)
                ?: DefaultDownloadTargetResolver.defaultDirectoryProbe(File(snapshot.directoryPath))
        if (status is TargetDirectoryStatus.Unavailable) {
            reportTargetUnavailable(downloadId, snapshot, status.reason)
            diagnosticReporter.report(
                SchedulingFallbackEvent(
                    fallbackKind = DownloadDirectoryFallbackKinds.LOCAL_DIR_UNAVAILABLE,
                    severity = DiagnosticSeverity.WARN,
                    outcome = "failed",
                    detailCode = FailureCode.InsufficientStorage.wireName,
                    operationId = "dl:$downloadId",
                    stage = "download-local-dir-unavailable",
                    extraData =
                        mapOf(
                            "targetDir" to snapshot.directoryPath,
                            "reason" to status.reason,
                        ),
                ),
            )
            throw DownloadFailureException(
                failureCode = FailureCode.InsufficientStorage,
                targetDirectoryUnavailable = true,
                message = "Download target directory unavailable (${snapshot.directoryPath}): ${status.reason}",
            )
        }
        return ResolvedDownloadTarget(dir = File(snapshot.directoryPath), isDefault = false)
    }

    override fun defaultDownloadDirectories(): List<File> =
        buildList {
            add(File(files.appDownloadsDir()))
            add(File(files.internalDownloadsDir()))
            val _ = runCatching { add(File(files.externalDownloadsDir())) }
        }.distinctBy { it.absolutePath }

    override fun candidateDownloadDirectories(targetDirSnapshot: String?): List<File> {
        val snapshot = targetDirSnapshot?.takeIf { it.isNotBlank() }
        if (snapshot != null && !isDefaultDownloadPath(snapshot)) {
            return listOf(File(snapshot))
        }
        return buildList {
            add(File(files.appDownloadsDir()))
            if (snapshot != null) add(File(snapshot))
            add(File(files.internalDownloadsDir()))
            val _ = runCatching { add(File(files.externalDownloadsDir())) }
        }.distinctBy { it.absolutePath }
    }

    override fun defaultSaveDirectory(): File = File(files.appDownloadsDir())

    private fun resolveDefaultTargetDir(downloadId: String): File {
        val internal = directoryFallback.internalDirectory()
        var dir =
            if (directoryFallback.isInternalFallbackActive()) {
                internal
            } else {
                directoryFallback.resolveDefaultDirectory()
            }

        if (!directoryFallback.isInternalFallbackActive() && dir.absolutePath == internal.absolutePath) {
            activateExternalDirectoryFallback(
                downloadId = downloadId,
                fromDir = dir,
                reason = "external_unavailable",
            )
            dir = internal
        }
        if (DownloadDirectorySupport.ensureWritableDirectory(dir)) return dir

        if (!directoryFallback.isInternalFallbackActive()) {
            activateExternalDirectoryFallback(
                downloadId = downloadId,
                fromDir = dir,
                reason = "external_unwritable",
            )
            if (DownloadDirectorySupport.ensureWritableDirectory(internal)) return internal
            reportLocalDirectoryUnavailable(downloadId, internal, null)
            throw localDirectoryFailure(internal, null)
        }

        reportLocalDirectoryUnavailable(downloadId, dir, null)
        throw localDirectoryFailure(dir, null)
    }

    private fun activateExternalDirectoryFallback(
        downloadId: String,
        fromDir: File,
        reason: String,
    ) {
        if (files.isInternalDownloadFallbackActive()) return
        files.activateInternalDownloadFallback()
        diagnosticReporter.report(
            SchedulingFallbackEvent(
                fallbackKind = DownloadDirectoryFallbackKinds.EXTERNAL_DIR_FALLBACK,
                severity = DiagnosticSeverity.WARN,
                outcome = "recovered",
                detailCode = FailureCode.InsufficientStorage.wireName,
                operationId = "dl:$downloadId",
                stage = "download-local-dir-fallback",
                extraData =
                    mapOf(
                        "fromDir" to fromDir.absolutePath,
                        "toDir" to directoryFallback.internalDirectory().absolutePath,
                        "reason" to reason,
                    ),
            ),
        )
    }

    private fun reportLocalDirectoryUnavailable(
        downloadId: String,
        targetDir: File,
        error: Throwable?,
    ) {
        diagnosticReporter.report(
            SchedulingFallbackEvent(
                fallbackKind = DownloadDirectoryFallbackKinds.LOCAL_DIR_UNAVAILABLE,
                severity = DiagnosticSeverity.WARN,
                outcome = "failed",
                detailCode = FailureCode.InsufficientStorage.wireName,
                operationId = "dl:$downloadId",
                stage = "download-local-dir-unavailable",
                extraData =
                    buildMap {
                        put("targetDir", targetDir.absolutePath)
                        error?.let { put("error", it.message ?: it::class.simpleName.orEmpty()) }
                    },
            ),
        )
    }

    private fun localDirectoryFailure(
        targetDir: File,
        cause: Throwable?,
    ): DownloadFailureException =
        DownloadFailureException(
            failureCode = FailureCode.InsufficientStorage,
            targetDirectoryUnavailable = true,
            message = "Download local directory unavailable: ${targetDir.absolutePath}",
            cause = cause,
        )

    private fun isDefaultDownloadPath(path: String?): Boolean {
        if (path.isNullOrBlank()) return true
        val normalized = File(path).absolutePath
        return listOf(
            files.appDownloadsDir(),
            files.externalDownloadsDir(),
            files.internalDownloadsDir(),
        ).any { File(it).absolutePath == normalized }
    }
}
