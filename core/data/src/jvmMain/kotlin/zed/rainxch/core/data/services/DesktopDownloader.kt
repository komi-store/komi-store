package zed.rainxch.core.data.services

import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.download.AtomicFileFinalizer
import zed.rainxch.core.data.download.DefaultDownloadTargetResolver
import zed.rainxch.core.data.download.DownloadAttemptSink
import zed.rainxch.core.data.download.DownloadFailureException
import zed.rainxch.core.data.download.DownloadFileKeyLock
import zed.rainxch.core.data.download.DownloadGatewayExecutor
import zed.rainxch.core.data.download.DownloadHttpCall
import zed.rainxch.core.data.download.DownloadHttpRequest
import zed.rainxch.core.data.download.DownloadStallWatchdog
import zed.rainxch.core.data.download.DownloadStoragePreflight
import zed.rainxch.core.data.download.DownloadTransferRequest
import zed.rainxch.core.data.download.NoOpActiveTransferTracker
import zed.rainxch.core.data.download.NoOpDownloadStoragePreflight
import zed.rainxch.core.data.download.PartialNaming
import zed.rainxch.core.data.download.PartialOrphanScanner
import zed.rainxch.core.data.download.RoutedAssetDownloader
import zed.rainxch.core.data.network.GithubAssetAuth
import zed.rainxch.core.data.network.OkHttpClientSupport
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.MonotonicClock
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.DownloadTargetResolver
import zed.rainxch.core.domain.network.DownloadTargetSnapshot
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.network.TargetDirectoryStatus
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.system.FileLocationsProvider
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

@Suppress("LongParameterList", "TooManyFunctions", "ReturnCount")
class DesktopDownloader(
    private val files: FileLocationsProvider,
    private val tokenStore: TokenStore,
    private val digestVerifier: DigestVerifier,
    private val gateway: NetworkGateway? = null,
    monotonicClock: MonotonicClock? = null,
    private val diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
    private val fileKeyLock: DownloadFileKeyLock = DownloadFileKeyLock(diagnosticReporter),
    shutdownFlushRegistry: DesktopShutdownFlushRegistry? = null,
    private val targetResolver: DownloadTargetResolver? = null,
    storagePreflight: DownloadStoragePreflight = NoOpDownloadStoragePreflight,
    atomicFileFinalizer: AtomicFileFinalizer = AtomicFileFinalizer(diagnosticReporter),
    private val proxyConfigProvider: () -> ProxyConfig = {
        ProxyManager.currentConfig(ProxyScope.DOWNLOAD)
    },
    private val downloadClientFactory: ((ProxyConfig) -> OkHttpClient)? = null,
) : Downloader,
    RoutedAssetDownloader {
    private val activeDownloads = ConcurrentHashMap<String, DownloadHttpCall>()
    private val idsByName = ConcurrentHashMap<String, MutableSet<String>>()
    private val cancelRequested = ConcurrentHashMap.newKeySet<String>()

    private val clientLock = Any()
    private var cachedConfig: ProxyConfig? = null
    private var cachedClient: OkHttpClient? = null

    private val stallWatchdog: DownloadStallWatchdog? =
        monotonicClock?.let { clock ->
            DownloadStallWatchdog(
                clock = clock,
                networkGenerationProvider = { gateway?.networkGeneration ?: 0L },
            )
        }

    private val executor =
        DownloadGatewayExecutor(
            gateway = gateway,
            fileKeyLock = fileKeyLock,
            stallWatchdog = stallWatchdog,
            digestVerifier = digestVerifier,
            activeTransferTracker = shutdownFlushRegistry ?: NoOpActiveTransferTracker,
            storagePreflight = storagePreflight,
            atomicFileFinalizer = atomicFileFinalizer,
            diagnosticReporter = diagnosticReporter,
        )

    private fun downloadClientForFlow(systemClient: AtomicReference<OkHttpClient?>): OkHttpClient {
        val config = proxyConfigProvider()
        if (config == ProxyConfig.System) {
            systemClient.get()?.let { return it }
            val created = buildClient(config)
            systemClient.set(created)
            return created
        }
        systemClient.getAndSet(null)?.let(::closeClient)
        return cachedDownloadClient(config)
    }

    private fun cachedDownloadClient(config: ProxyConfig): OkHttpClient =
        synchronized(clientLock) {
            cachedClient?.takeIf { cachedConfig == config }?.let { return it }
            val replacement = buildClient(config)
            val previous = cachedClient
            cachedConfig = config
            cachedClient = replacement
            previous?.let(::closeClient)
            return replacement
        }

    private fun closeClient(client: OkHttpClient) = OkHttpClientSupport.closeClient(client)

    private fun buildClient(config: ProxyConfig): OkHttpClient =
        downloadClientFactory?.invoke(config)
            ?: OkHttpClientSupport.configureDownloadBuilder(OkHttpClient.Builder(), config).build()

    override fun download(
        url: String,
        suggestedFileName: String?,
        bypassMirror: Boolean,
        identity: AssetIdentity?,
    ): Flow<DownloadProgress> = download(url, suggestedFileName, bypassMirror, identity, targetDirSnapshot = null)

    override fun download(
        url: String,
        suggestedFileName: String?,
        bypassMirror: Boolean,
        identity: AssetIdentity?,
        targetDirSnapshot: String?,
    ): Flow<DownloadProgress> =
        downloadRouted(
            url = url,
            suggestedFileName = suggestedFileName,
            bypassMirror = bypassMirror,
            identity = identity,
            targetDirSnapshot = targetDirSnapshot,
        )

    override fun downloadRouted(
        url: String,
        suggestedFileName: String?,
        bypassMirror: Boolean,
        identity: AssetIdentity?,
        targetDirSnapshot: String?,
        isMirrorAttempt: Boolean,
        forceCloseConnection: Boolean,
        attemptSink: DownloadAttemptSink?,
    ): Flow<DownloadProgress> =
        flow {
            val downloadId = UUID.randomUUID().toString()
            val dir = resolveWritableTargetDir(targetDirSnapshot, downloadId)
            val safeName = resolveSafeName(url, suggestedFileName)
            Logger.d { "Starting download: $url (id=$downloadId, partial=${PartialNaming.part(safeName)})" }

            idsByName.computeIfAbsent(safeName) { ConcurrentHashMap.newKeySet() }.add(downloadId)
            val systemClient = AtomicReference<OkHttpClient?>(null)
            val activeClient = AtomicReference<OkHttpClient?>(null)
            try {
                executor.executeDownload(
                    request =
                        DownloadTransferRequest(
                            downloadId = downloadId,
                            initialUrl = url,
                            safeName = safeName,
                            targetDir = dir,
                            bypassMirror = bypassMirror,
                            identity = identity,
                            isMirrorAttempt = isMirrorAttempt,
                            forceCloseConnection = forceCloseConnection,
                            attemptSink = attemptSink,
                        ),
                    isCancelled = { downloadId in cancelRequested },
                    registerCall = { call ->
                        activeDownloads[downloadId] = call
                        if (downloadId in cancelRequested) call.cancel()
                    },
                    callFactory = { req ->
                        val okRequest = buildRequest(req)
                        val client = downloadClientForFlow(systemClient)
                        activeClient.set(client)
                        OkHttpClientSupport.wrapCall(client.newCall(okRequest))
                    },
                    emit = { progress -> emit(progress) },
                    evictConnections = { activeClient.get()?.let(OkHttpClientSupport::evictClientConnections) },
                )
            } finally {
                activeClient.set(null)
                systemClient.getAndSet(null)?.let(::closeClient)
                activeDownloads.remove(downloadId)
                cancelRequested.remove(downloadId)
                idsByName.computeIfPresent(safeName) { _, set ->
                    set.remove(downloadId)
                    if (set.isEmpty()) null else set
                }
            }
        }.flowOn(Dispatchers.IO)

    private suspend fun resolveWritableTargetDir(
        targetDirSnapshot: String?,
        downloadId: String,
    ): File {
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
                    return dir
                }
            }
        val status =
            targetResolver?.verifyWritable(snapshot)
                ?: DefaultDownloadTargetResolver.defaultDirectoryProbe(File(snapshot.directoryPath))
        if (status is TargetDirectoryStatus.Unavailable) {
            // Never silently fall back to another volume when the resolved target is unavailable.
            diagnosticReporter.report(
                SchedulingFallbackEvent(
                    fallbackKind = FALLBACK_TARGET_UNAVAILABLE,
                    severity = DiagnosticSeverity.WARN,
                    outcome = "failed",
                    detailCode = FailureCode.InsufficientStorage.wireName,
                    operationId = "dl:$downloadId",
                    stage = "download-target-resolve",
                    extraData =
                        mapOf(
                            "targetDir" to snapshot.directoryPath,
                            "isCustomDirectory" to snapshot.isCustomDirectory.toString(),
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
        return File(snapshot.directoryPath)
    }

    private fun resolveSafeName(
        url: String,
        suggestedFileName: String?,
    ): String {
        val rawName =
            suggestedFileName?.takeIf { it.isNotBlank() }
                ?: url
                    .substringAfterLast('/')
                    .substringBefore('?')
                    .substringBefore('#')
                    .ifBlank { "asset-${UUID.randomUUID()}" }
        val safeName = rawName.substringAfterLast('/').substringAfterLast('\\')
        require(safeName.isNotBlank() && safeName != "." && safeName != "..") {
            "Invalid file name: $rawName"
        }
        return safeName
    }

    private suspend fun buildRequest(req: DownloadHttpRequest): Request {
        val token = if (req.includeAuth && GithubAssetAuth.isGithubHost(req.url)) githubToken() else null
        return OkHttpClientSupport.buildDownloadRequest(req, token)
    }

    private suspend fun githubToken(): String? =
        try {
            tokenStore
                .currentToken()
                ?.accessToken
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    override suspend fun reclaimOrphanedPartials(claimedNames: Set<String>): Int =
        withContext(Dispatchers.IO) {
            val liveNames = claimedNames + idsByName.keys
            var removed = 0
            for (dir in defaultDownloadDirectories()) {
                removed += PartialOrphanScanner.reclaimOrphans(dir, liveNames)
            }
            if (removed > 0) Logger.d { "Reclaimed $removed orphaned partial file(s)" }
            removed
        }

    private fun defaultDownloadDirectories(): List<File> =
        listOf(
            File(files.userDownloadsDir()),
            File(files.internalDownloadsDir()),
        ).distinctBy { it.absolutePath }

    override suspend fun saveToFile(
        url: String,
        suggestedFileName: String?,
    ): String =
        withContext(Dispatchers.IO) {
            val safeName = resolveSafeName(url, suggestedFileName)
            val file = File(files.userDownloadsDir(), safeName)
            Logger.d { "saveToFile downloading file..." }
            download(url, suggestedFileName).collect { }
            file.absolutePath
        }

    override suspend fun getDownloadedFilePath(fileName: String): String? = getDownloadedFilePath(fileName, targetDirSnapshot = null)

    override suspend fun getDownloadedFilePath(
        fileName: String,
        targetDirSnapshot: String?,
    ): String? =
        withContext(Dispatchers.IO) {
            val dir = File(targetDirSnapshot ?: files.userDownloadsDir())
            val file = File(dir, fileName)
            if (file.exists() && file.length() > 0) file.absolutePath else null
        }

    override suspend fun cancelDownload(fileName: String): Boolean =
        withContext(Dispatchers.IO) {
            val ids = idsByName.remove(fileName)?.toList().orEmpty()
            if (ids.isEmpty()) return@withContext false

            for (id in ids) {
                cancelRequested.add(id)
                activeDownloads.remove(id)?.takeIf { !it.isCanceled() }?.cancel()
            }
            true
        }

    override suspend fun discardPartial(fileName: String): Boolean = discardPartial(fileName, targetDirSnapshot = null)

    override suspend fun discardPartial(
        fileName: String,
        targetDirSnapshot: String?,
    ): Boolean =
        withContext(Dispatchers.IO) {
            cancelDownload(fileName)
            val dir = File(targetDirSnapshot ?: files.userDownloadsDir())
            val fileKey = "${dir.absolutePath}|$fileName"
            fileKeyLock.withFileKeyLock(fileKey = fileKey) {
                deletePartialPair(dir, fileName)
            }
        }

    private fun deletePartialPair(
        dir: File,
        safeName: String,
    ): Boolean {
        val partRemoved = File(dir, PartialNaming.part(safeName)).delete()
        val metaRemoved = File(dir, PartialNaming.meta(safeName)).delete()
        return partRemoved || metaRemoved
    }

    private companion object {
        private const val FALLBACK_TARGET_UNAVAILABLE = "DownloadTargetUnavailable"
    }
}
