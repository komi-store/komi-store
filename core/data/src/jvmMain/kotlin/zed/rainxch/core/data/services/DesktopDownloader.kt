package zed.rainxch.core.data.services

import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.download.AtomicFileFinalizer
import zed.rainxch.core.data.download.DefaultDownloadTargetResolver
import zed.rainxch.core.data.download.DownloadFailureException
import zed.rainxch.core.data.download.DownloadFileKeyLock
import zed.rainxch.core.data.download.DownloadGatewayExecutor
import zed.rainxch.core.data.download.DownloadHttpCall
import zed.rainxch.core.data.download.DownloadHttpRequest
import zed.rainxch.core.data.download.DownloadHttpResponse
import zed.rainxch.core.data.download.DownloadStallWatchdog
import zed.rainxch.core.data.download.DownloadStoragePreflight
import zed.rainxch.core.data.download.DownloadTransferRequest
import zed.rainxch.core.data.download.NoOpActiveTransferTracker
import zed.rainxch.core.data.download.NoOpDownloadStoragePreflight
import zed.rainxch.core.data.download.OrphanPolicy
import zed.rainxch.core.data.download.OrphanVerdict
import zed.rainxch.core.data.download.PartialNaming
import zed.rainxch.core.data.network.GithubAssetAuth
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.network.Socks5AuthSocketFactory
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
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@Suppress("LongParameterList", "TooManyFunctions")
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
) : Downloader {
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
        )

    private fun downloadClient(): OkHttpClient {
        val config = ProxyManager.currentConfig(ProxyScope.DOWNLOAD)
        if (!config.isCacheable()) return buildClient(config)
        synchronized(clientLock) {
            cachedClient?.takeIf { cachedConfig == config }?.let { return it }
            cachedClient?.connectionPool?.evictAll()
            return buildClient(config).also {
                cachedConfig = config
                cachedClient = it
            }
        }
    }

    private fun ProxyConfig.isCacheable(): Boolean =
        when (this) {
            ProxyConfig.None, is ProxyConfig.Http, is ProxyConfig.Socks -> true
            ProxyConfig.System -> false
        }

    private fun buildClient(config: ProxyConfig): OkHttpClient =
        OkHttpClient
            .Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(READ_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .apply {
                when (config) {
                    is ProxyConfig.None -> {
                        proxy(Proxy.NO_PROXY)
                    }

                    is ProxyConfig.System -> {}

                    is ProxyConfig.Http -> {
                        proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(config.host, config.port)))
                        val username = config.username
                        if (!username.isNullOrEmpty()) {
                            val password = config.password.orEmpty()
                            proxyAuthenticator { _, response ->
                                if (response.request.header("Proxy-Authorization") != null) {
                                    return@proxyAuthenticator null
                                }
                                response.request
                                    .newBuilder()
                                    .header(
                                        "Proxy-Authorization",
                                        Credentials.basic(username, password),
                                    ).build()
                            }
                        }
                    }

                    is ProxyConfig.Socks -> {
                        val username = config.username
                        if (!username.isNullOrEmpty()) {
                            proxy(Proxy.NO_PROXY)
                            socketFactory(
                                Socks5AuthSocketFactory(
                                    proxyHost = config.host,
                                    proxyPort = config.port,
                                    username = username,
                                    password = config.password,
                                ),
                            )
                        } else {
                            proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(config.host, config.port)))
                        }
                    }
                }
            }.build()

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
        flow {
            val downloadId = UUID.randomUUID().toString()
            val dir = resolveWritableTargetDir(targetDirSnapshot, downloadId)
            val safeName = resolveSafeName(url, suggestedFileName)
            Logger.d { "Starting download: $url (id=$downloadId, partial=${PartialNaming.part(safeName)})" }

            idsByName.computeIfAbsent(safeName) { ConcurrentHashMap.newKeySet() }.add(downloadId)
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
                        ),
                    isCancelled = { downloadId in cancelRequested },
                    registerCall = { call ->
                        activeDownloads[downloadId] = call
                        if (downloadId in cancelRequested) call.cancel()
                    },
                    callFactory = { req ->
                        val okRequest = buildRequest(req)
                        OkHttpDownloadCall(downloadClient().newCall(okRequest))
                    },
                    emit = { progress -> emit(progress) },
                )
            } finally {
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
        return Request
            .Builder()
            .url(req.url)
            .apply {
                if (token != null) {
                    header("Authorization", "Bearer $token")
                    if (GithubAssetAuth.isGithubApiHost(req.url)) {
                        header("Accept", "application/octet-stream")
                    }
                }
                if (req.rangeHeader != null) header("Range", req.rangeHeader)
            }.build()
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
            val dir = File(files.userDownloadsDir())
            if (!dir.exists()) return@withContext 0

            val names = dir.list()?.toList().orEmpty()
            val liveNames = claimedNames + idsByName.keys
            val legacyPartNames = names.filter { PartialNaming.isLegacyPartFile(it) }
            val metaNames = names.filter { PartialNaming.isMetaFile(it) }
            val assetNames =
                (
                    legacyPartNames.mapNotNull { PartialNaming.assetNameOfPart(it) } +
                        metaNames.mapNotNull { PartialNaming.assetNameOfMeta(it) }
                ).toSet()

            var removed = 0
            for (assetName in assetNames) {
                val part = File(dir, PartialNaming.part(assetName))
                val meta = File(dir, PartialNaming.meta(assetName))

                val verdict =
                    OrphanPolicy.classify(
                        partExists = part.exists(),
                        metaExists = meta.exists(),
                        isClaimed = assetName in liveNames,
                    )
                removed += applyVerdict(verdict, part, meta)

                if (assetName in liveNames) continue
                legacyPartNames
                    .filter { PartialNaming.assetNameOfPart(it) == assetName && it != part.name }
                    .map { File(dir, it) }
                    .forEach { if (it.delete()) removed++ }
            }
            if (removed > 0) Logger.d { "Reclaimed $removed orphaned partial file(s)" }
            removed
        }

    private fun applyVerdict(
        verdict: OrphanVerdict,
        part: File,
        meta: File,
    ): Int {
        var removed = 0
        when (verdict) {
            OrphanVerdict.KEEP -> Unit
            OrphanVerdict.DROP_PART_ONLY -> if (part.delete()) removed++
            OrphanVerdict.DROP_META_ONLY -> if (meta.delete()) removed++
        }
        return removed
    }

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

    private class OkHttpDownloadCall(
        private val delegate: Call,
    ) : DownloadHttpCall {
        override fun execute(): DownloadHttpResponse = OkHttpDownloadResponse(delegate.execute())

        override fun cancel() {
            delegate.cancel()
        }

        override fun isCanceled(): Boolean = delegate.isCanceled()
    }

    private class OkHttpDownloadResponse(
        private val delegate: Response,
    ) : DownloadHttpResponse {
        override val statusCode: Int get() = delegate.code
        override val contentLength: Long get() = delegate.body.contentLength()

        override fun header(name: String): String? = delegate.header(name)

        override fun openBodyStream(): InputStream = delegate.body.byteStream()

        override fun close() {
            delegate.close()
        }
    }

    private companion object {
        private const val CONNECT_TIMEOUT_SECONDS = 30L
        private const val READ_WRITE_TIMEOUT_SECONDS = 60L
        private const val FALLBACK_TARGET_UNAVAILABLE = "DownloadTargetUnavailable"
    }
}
