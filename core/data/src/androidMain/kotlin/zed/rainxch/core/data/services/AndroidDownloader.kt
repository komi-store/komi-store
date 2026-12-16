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
import zed.rainxch.core.data.download.DownloadDirectoryFallback
import zed.rainxch.core.data.download.DownloadDirectoryFallbackKinds
import zed.rainxch.core.data.download.DownloadDirectorySupport
import zed.rainxch.core.data.download.DownloadFailureException
import zed.rainxch.core.data.download.DownloadFileKeyLock
import zed.rainxch.core.data.download.DownloadGatewayExecutor
import zed.rainxch.core.data.download.DownloadHttpCall
import zed.rainxch.core.data.download.DownloadHttpRequest
import zed.rainxch.core.data.download.DownloadHttpResponse
import zed.rainxch.core.data.download.DownloadStallWatchdog
import zed.rainxch.core.data.download.DownloadStoragePreflight
import zed.rainxch.core.data.download.DownloadTransferRequest
import zed.rainxch.core.data.download.NoOpDownloadStoragePreflight
import zed.rainxch.core.data.download.PartialNaming
import zed.rainxch.core.data.download.PartialOrphanScanner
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
import zed.rainxch.core.domain.system.FileLocationsProvider
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@Suppress("LongParameterList", "TooManyFunctions", "ReturnCount", "LongMethod")
class AndroidDownloader(
    private val files: FileLocationsProvider,
    private val tokenStore: TokenStore,
    private val digestVerifier: DigestVerifier,
    private val gateway: NetworkGateway? = null,
    monotonicClock: MonotonicClock? = null,
    private val diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
    private val fileKeyLock: DownloadFileKeyLock = DownloadFileKeyLock(diagnosticReporter),
    private val targetResolver: DownloadTargetResolver? = null,
    storagePreflight: DownloadStoragePreflight = NoOpDownloadStoragePreflight,
    atomicFileFinalizer: AtomicFileFinalizer = AtomicFileFinalizer(diagnosticReporter),
    private val proxyConfigProvider: () -> ProxyConfig = {
        ProxyManager.currentConfig(ProxyScope.DOWNLOAD)
    },
    private val downloadClientFactory: ((ProxyConfig) -> OkHttpClient)? = null,
) : Downloader {
    private val activeDownloads = ConcurrentHashMap<String, DownloadHttpCall>()
    private val idsByName = ConcurrentHashMap<String, MutableSet<String>>()
    private val cancelRequested = ConcurrentHashMap.newKeySet<String>()

    private val clientLock = Any()
    private var cachedConfig: ProxyConfig? = null
    private var cachedClient: OkHttpClient? = null

    private val directoryFallback =
        object : DownloadDirectoryFallback {
            override fun resolveDefaultDirectory(): File = File(files.appDownloadsDir())

            override fun internalDirectory(): File = File(files.internalDownloadsDir())

            override fun isInternalFallbackActive(): Boolean = files.isInternalDownloadFallbackActive()

            override fun activateInternalFallback() {
                files.activateInternalDownloadFallback()
            }
        }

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

    private fun closeClient(client: OkHttpClient) {
        runCatching { client.connectionPool.evictAll() }
        runCatching { client.dispatcher.executorService.shutdown() }
    }

    private fun buildClient(config: ProxyConfig): OkHttpClient = downloadClientFactory?.invoke(config) ?: defaultBuildClient(config)

    private fun defaultBuildClient(config: ProxyConfig): OkHttpClient =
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

                    is ProxyConfig.System -> {
                        proxySelector(ProxySelector.getDefault())
                    }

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
            val resolvedTarget = resolveWritableTargetDir(targetDirSnapshot, downloadId)
            val safeName = resolveSafeName(url, suggestedFileName)
            Logger.d {
                "Starting download: $url (id=$downloadId, target=${resolvedTarget.dir.absolutePath}, " +
                    "partial=${PartialNaming.part(safeName)})"
            }

            idsByName.computeIfAbsent(safeName) { ConcurrentHashMap.newKeySet() }.add(downloadId)
            val systemClient = AtomicReference<OkHttpClient?>(null)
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
                            isDefaultTargetDir = resolvedTarget.isDefault,
                            directoryFallback = if (resolvedTarget.isDefault) directoryFallback else null,
                        ),
                    isCancelled = { downloadId in cancelRequested },
                    registerCall = { call ->
                        activeDownloads[downloadId] = call
                        if (downloadId in cancelRequested) call.cancel()
                    },
                    callFactory = { req ->
                        val okRequest = buildRequest(req)
                        OkHttpDownloadCall(downloadClientForFlow(systemClient).newCall(okRequest))
                    },
                    emit = { progress -> emit(progress) },
                )
            } finally {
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
    ): ResolvedDownloadsTarget {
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
            return ResolvedDownloadsTarget(
                dir = resolveDefaultTargetDir(downloadId),
                isDefault = true,
            )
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
        return ResolvedDownloadsTarget(dir = File(snapshot.directoryPath), isDefault = false)
    }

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
                    .ifBlank { "asset-${UUID.randomUUID()}.apk" }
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
                ?: File(files.appDownloadsDir(), safeName).absolutePath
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
            cancelDownload(fileName)
            var removed = false
            for (dir in candidateDownloadDirectories(targetDirSnapshot)) {
                val fileKey = "${dir.absolutePath}|$fileName"
                fileKeyLock.withFileKeyLock(fileKey = fileKey) {
                    if (deletePartialPair(dir, fileName)) removed = true
                }
            }
            removed
        }

    private fun defaultDownloadDirectories(): List<File> =
        buildList {
            add(File(files.appDownloadsDir()))
            add(File(files.internalDownloadsDir()))
            runCatching { add(File(files.externalDownloadsDir())) }
        }.distinctBy { it.absolutePath }

    private fun candidateDownloadDirectories(targetDirSnapshot: String?): List<File> {
        val snapshot = targetDirSnapshot?.takeIf { it.isNotBlank() }
        if (snapshot != null && !isDefaultDownloadPath(snapshot)) {
            return listOf(File(snapshot))
        }
        return buildList {
            add(File(files.appDownloadsDir()))
            if (snapshot != null) add(File(snapshot))
            add(File(files.internalDownloadsDir()))
            runCatching { add(File(files.externalDownloadsDir())) }
        }.distinctBy { it.absolutePath }
    }

    private fun deletePartialPair(
        dir: File,
        safeName: String,
    ): Boolean {
        val partRemoved = File(dir, PartialNaming.part(safeName)).delete()
        val metaRemoved = File(dir, PartialNaming.meta(safeName)).delete()
        return partRemoved || metaRemoved
    }

    private data class ResolvedDownloadsTarget(
        val dir: File,
        val isDefault: Boolean,
    )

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
