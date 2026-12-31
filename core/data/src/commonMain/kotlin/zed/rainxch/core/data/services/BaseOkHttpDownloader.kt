package zed.rainxch.core.data.services

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.download.ActiveTransferTracker
import zed.rainxch.core.data.download.AtomicFileFinalizer
import zed.rainxch.core.data.download.DownloadAttemptSink
import zed.rainxch.core.data.download.DownloadDirectoryFallback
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
import zed.rainxch.core.data.network.awaitLoaded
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
import zed.rainxch.core.domain.network.DownloadTargetSnapshot
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

@Suppress("LongParameterList", "TooManyFunctions")
abstract class BaseOkHttpDownloader(
    private val tokenStore: TokenStore,
    digestVerifier: DigestVerifier,
    gateway: NetworkGateway? = null,
    monotonicClock: MonotonicClock? = null,
    protected val diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
    protected val fileKeyLock: DownloadFileKeyLock = DownloadFileKeyLock(diagnosticReporter),
    activeTransferTracker: ActiveTransferTracker = NoOpActiveTransferTracker,
    storagePreflight: DownloadStoragePreflight = NoOpDownloadStoragePreflight,
    atomicFileFinalizer: AtomicFileFinalizer = AtomicFileFinalizer(diagnosticReporter),
    private val proxyConfigFlow: StateFlow<ProxyConfig?>? = null,
    private val proxyConfigProvider: () -> ProxyConfig = {
        ProxyManager.currentConfig(ProxyScope.DOWNLOAD)
    },
    private val downloadClientFactory: ((ProxyConfig) -> OkHttpClient)? = null,
) : Downloader,
    RoutedAssetDownloader {
    protected data class ResolvedDownloadTarget(
        val dir: File,
        val isDefault: Boolean = false,
        val directoryFallback: DownloadDirectoryFallback? = null,
    )

    protected open val fallbackExtension: String = ""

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
            activeTransferTracker = activeTransferTracker,
            storagePreflight = storagePreflight,
            atomicFileFinalizer = atomicFileFinalizer,
            diagnosticReporter = diagnosticReporter,
        )

    protected abstract suspend fun resolveAttemptTargetDir(
        targetDirSnapshot: String?,
        downloadId: String,
    ): ResolvedDownloadTarget

    protected abstract fun defaultDownloadDirectories(): List<File>

    protected abstract fun candidateDownloadDirectories(targetDirSnapshot: String?): List<File>

    protected abstract fun defaultSaveDirectory(): File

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
        hasNextRoute: Boolean,
    ): Flow<DownloadProgress> =
        channelFlow {
            val _ = proxyConfigFlow?.awaitLoaded()
            val downloadId = Uuid.random().toString()
            val resolvedTarget = resolveAttemptTargetDir(targetDirSnapshot, downloadId)
            val safeName = resolveSafeName(url, suggestedFileName)
            Logger.d {
                "Starting download: $url (id=$downloadId, target=${resolvedTarget.dir.absolutePath}, " +
                    "partial=${PartialNaming.part(safeName)})"
            }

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
                            targetDir = resolvedTarget.dir,
                            bypassMirror = bypassMirror,
                            identity = identity,
                            isMirrorAttempt = isMirrorAttempt,
                            isDefaultTargetDir = resolvedTarget.isDefault,
                            directoryFallback = resolvedTarget.directoryFallback,
                            forceCloseConnection = forceCloseConnection,
                            attemptSink = attemptSink,
                            hasNextRoute = hasNextRoute,
                            onQueued = { progress -> trySend(progress) },
                        ),
                    isCancelled = { downloadId in cancelRequested },
                    registerCall = { call ->
                        activeDownloads[downloadId] = call
                        if (downloadId in cancelRequested) call.cancel()
                    },
                    callFactory = { req -> buildRoutedCall(req, systemClient, activeClient, hasNextRoute) },
                    emit = { progress -> send(progress) },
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

    private suspend fun buildRoutedCall(
        req: zed.rainxch.core.data.download.DownloadHttpRequest,
        systemClient: AtomicReference<OkHttpClient?>,
        activeClient: AtomicReference<OkHttpClient?>,
        hasNextRoute: Boolean,
    ): zed.rainxch.core.data.download.DownloadHttpCall {
        val okRequest = buildRequest(req)
        val baseClient = downloadClientForFlow(systemClient)
        val client =
            if (hasNextRoute) {
                baseClient
                    .newBuilder()
                    .connectTimeout(INTERMEDIATE_TTFB_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
            } else {
                baseClient
            }
        activeClient.set(client)
        return OkHttpClientSupport.wrapCall(client.newCall(okRequest))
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

    override suspend fun saveToFile(
        url: String,
        suggestedFileName: String?,
    ): String =
        withContext(Dispatchers.IO) {
            val safeName = resolveSafeName(url, suggestedFileName)
            Logger.d { "saveToFile downloading file..." }
            download(url, suggestedFileName).collect { }
            getDownloadedFilePath(safeName)
                ?: File(defaultSaveDirectory(), safeName).absolutePath
        }

    override suspend fun getDownloadedFilePath(fileName: String): String? = getDownloadedFilePath(fileName, targetDirSnapshot = null)

    override suspend fun getDownloadedFilePath(
        fileName: String,
        targetDirSnapshot: String?,
    ): String? =
        withContext(Dispatchers.IO) {
            candidateDownloadDirectories(targetDirSnapshot)
                .asSequence()
                .map { File(it, fileName) }
                .firstOrNull { it.exists() && it.length() > 0 }
                ?.absolutePath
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
            var removed = false
            for (dir in candidateDownloadDirectories(targetDirSnapshot)) {
                val fileKey = "${dir.absolutePath}|$fileName"
                // Another download is writing this file, so its part is not ours to delete.
                if (fileKeyLock.isLocked(fileKey)) continue
                fileKeyLock.withFileKeyLock(fileKey = fileKey) {
                    if (deletePartialPair(dir, fileName)) removed = true
                }
            }
            removed
        }

    protected fun reportTargetUnavailable(
        downloadId: String,
        snapshot: DownloadTargetSnapshot,
        reason: String,
    ) {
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
                        "reason" to reason,
                    ),
            ),
        )
    }

    protected fun resolveSafeName(
        url: String,
        suggestedFileName: String?,
    ): String {
        val rawName =
            suggestedFileName?.takeIf { it.isNotBlank() }
                ?: url
                    .substringAfterLast('/')
                    .substringBefore('?')
                    .substringBefore('#')
                    .ifBlank { "asset-${Uuid.random()}$fallbackExtension" }
        val safeName = rawName.substringAfterLast('/').substringAfterLast('\\')
        require(safeName.isNotBlank() && safeName != "." && safeName != "..") {
            "Invalid file name: $rawName"
        }
        return safeName
    }

    private fun downloadClientForFlow(systemClient: AtomicReference<OkHttpClient?>): OkHttpClient {
        val config = proxyConfigFlow?.value ?: proxyConfigProvider()
        return if (config == ProxyConfig.System) {
            // ProxyConfig.System uses a dedicated ephemeral client per flow so system proxy changes apply cleanly.
            systemClient.get() ?: buildClient(config).also(systemClient::set)
        } else {
            systemClient.getAndSet(null)?.let(::closeClient)
            cachedDownloadClient(config)
        }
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

    private suspend fun buildRequest(req: DownloadHttpRequest): Request {
        val token = if (req.includeAuth && GithubAssetAuth.isGithubHost(req.url)) githubToken() else null
        return OkHttpClientSupport.buildDownloadRequest(req, token)
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun githubToken(): String? =
        try {
            tokenStore
                .currentToken()
                ?.accessToken
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private fun deletePartialPair(
        dir: File,
        safeName: String,
    ): Boolean {
        val partRemoved = File(dir, PartialNaming.part(safeName)).delete()
        val metaRemoved = File(dir, PartialNaming.meta(safeName)).delete()
        return partRemoved || metaRemoved
    }

    protected companion object {
        const val FALLBACK_TARGET_UNAVAILABLE = "DownloadTargetUnavailable"
        const val INTERMEDIATE_TTFB_SECONDS = 5L
    }
}
