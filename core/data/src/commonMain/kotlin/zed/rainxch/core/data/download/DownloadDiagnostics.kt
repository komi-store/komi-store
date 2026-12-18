package zed.rainxch.core.data.download

import okhttp3.internal.http2.StreamResetException
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException

class DownloadHttpStatusException(
    val statusCode: Int,
    message: String = "HTTP $statusCode",
) : IOException(message)

enum class DownloadFailureKind(
    val wireName: String,
) {
    StallTimeout("stall_timeout"),
    GatewayRefused("gateway_refused"),
    LocalStorage("local_storage"),
    AssetGone("asset_gone"),
    DigestMismatch("digest_mismatch"),
    HttpStatus("http_status"),
    TlsError("tls_error"),
    DnsError("dns_error"),
    ConnectTimeout("connect_timeout"),
    PeerConnectionClosed("peer_connection_closed"),
    Unexpected("unexpected"),
}

data class DownloadAttemptSnapshot(
    val lastHost: String,
    val resumeFrom: Long,
    val bytesReceived: Long,
    val httpStatus: Int? = null,
)

fun interface DownloadAttemptSink {
    fun onAttemptFailed(
        snapshot: DownloadAttemptSnapshot,
        error: Throwable,
    )
}

data class DownloadRouteContext(
    val routingMode: String,
    val enabledPool: String,
    val activeRoute: String,
    val hopIndex: Int,
    val routeCount: Int,
    val proxyMode: String,
)

@Suppress("TooManyFunctions")
internal object DownloadDiagnostics {
    const val KIND_ROUTE_FAILOVER = "DownloadRouteFailover"
    const val KIND_TRANSFER_FAILED = "DownloadTransferFailed"
    private const val MAX_SUMMARY_CHARS = 240
    private const val HTTP_CLIENT_ERROR_MIN = 400
    private const val INITIAL_CAUSE_CAPACITY = 4
    private const val MAX_CAUSE_DEPTH = 8
    private val URL_QUERY_REGEX = Regex("""(https?://[^\s?#]+)\?[^\s]*""")
    private val PEER_CLOSED_MARKERS =
        listOf(
            "connection closed",
            "connection reset",
            "unexpected end of stream",
            "broken pipe",
            "incomplete download",
        )

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    fun classifyFailure(
        error: Throwable,
        httpStatus: Int? = null,
    ): DownloadFailureKind {
        for (node in causalChain(error)) {
            classifySingleNode(node)?.let { return it }
        }
        return if (httpStatus != null && httpStatus >= HTTP_CLIENT_ERROR_MIN) {
            DownloadFailureKind.HttpStatus
        } else {
            DownloadFailureKind.Unexpected
        }
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private fun classifySingleNode(node: Throwable): DownloadFailureKind? {
        val msg = node.message.orEmpty()
        return when {
            node is DownloadFailureException -> {
                classifyDownloadFailureException(node)
            }

            node is AssetSourceGoneException -> {
                DownloadFailureKind.AssetGone
            }

            node is LocalIoFailure -> {
                DownloadFailureKind.LocalStorage
            }

            node is DownloadHttpStatusException || node is HttpStatusException -> {
                DownloadFailureKind.HttpStatus
            }

            msg.contains("Download stalled", ignoreCase = true) -> {
                DownloadFailureKind.StallTimeout
            }

            node is SSLException || node is CertPathValidatorException || node is CertificateException -> {
                DownloadFailureKind.TlsError
            }

            node is UnknownHostException -> {
                DownloadFailureKind.DnsError
            }

            node is SocketTimeoutException || node is ConnectException -> {
                DownloadFailureKind.ConnectTimeout
            }

            node is EOFException || node is StreamResetException -> {
                DownloadFailureKind.PeerConnectionClosed
            }

            node is IOException && PEER_CLOSED_MARKERS.any { msg.contains(it, ignoreCase = true) } -> {
                DownloadFailureKind.PeerConnectionClosed
            }

            msg.contains("digest", ignoreCase = true) && msg.contains("mismatch", ignoreCase = true) -> {
                DownloadFailureKind.DigestMismatch
            }

            else -> {
                null
            }
        }
    }

    private fun classifyDownloadFailureException(error: DownloadFailureException): DownloadFailureKind =
        if (error.targetDirectoryUnavailable || error.failureCode == FailureCode.InsufficientStorage) {
            DownloadFailureKind.LocalStorage
        } else {
            DownloadFailureKind.GatewayRefused
        }

    fun shouldEvictConnections(kind: DownloadFailureKind): Boolean =
        kind == DownloadFailureKind.PeerConnectionClosed ||
            kind == DownloadFailureKind.TlsError ||
            kind == DownloadFailureKind.StallTimeout ||
            kind == DownloadFailureKind.ConnectTimeout

    fun extractHttpStatus(
        error: Throwable,
        recordedStatus: Int? = null,
    ): Int? =
        causalChain(error).firstNotNullOfOrNull { node ->
            when (node) {
                is DownloadHttpStatusException -> node.statusCode
                is HttpStatusException -> node.statusCode
                is AssetSourceGoneException -> node.statusCode
                else -> null
            }
        } ?: recordedStatus

    fun sanitizeHost(rawHost: String?): String {
        val cleaned = rawHost?.trim().orEmpty()
        if (cleaned.isEmpty()) return "unknown"
        return cleaned
            .substringAfter("://", cleaned)
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .ifBlank { "unknown" }
    }

    fun sanitizeSummary(raw: String?): String {
        val text =
            raw
                ?.replace('\n', ' ')
                ?.replace('\r', ' ')
                ?.trim()
                .orEmpty()
        if (text.isEmpty()) return ""
        val stripped = URL_QUERY_REGEX.replace(text) { match -> match.groupValues[1] }
        return if (stripped.length <= MAX_SUMMARY_CHARS) stripped else stripped.take(MAX_SUMMARY_CHARS)
    }

    fun currentProxyModeLabel(): String =
        when (ProxyManager.currentConfig(ProxyScope.DOWNLOAD)) {
            ProxyConfig.None -> "none"
            ProxyConfig.System -> "system"
            is ProxyConfig.Http -> "http"
            is ProxyConfig.Socks -> "socks"
        }

    fun defaultRouteContext(
        initialUrl: String,
        isMirrorAttempt: Boolean,
    ): DownloadRouteContext {
        val snapshot = ProxyManager.currentRoutePlanSnapshot()
        val activeHost = sanitizeHost(GatewayNetworkRunner.extractHost(initialUrl, "unknown"))
        val activeRoute =
            if (isMirrorAttempt) {
                ProxyManager.stickyRouteId(zed.rainxch.core.domain.model.mirror.TrafficKind.RELEASE_ASSET) ?: activeHost
            } else {
                zed.rainxch.core.domain.model.mirror.MirrorConfig.DIRECT_ID
            }
        val routeCount =
            ProxyManager
                .allowedRoutes(zed.rainxch.core.domain.model.mirror.TrafficKind.RELEASE_ASSET)
                .size
                .coerceAtLeast(1)
        return DownloadRouteContext(
            routingMode = snapshot.routingModeWireName(),
            enabledPool = snapshot.enabledPoolWireLabel(),
            activeRoute = activeRoute,
            hopIndex = 0,
            routeCount = routeCount,
            proxyMode = currentProxyModeLabel(),
        )
    }

    @Suppress("LongParameterList")
    fun reportRouteFailover(
        reporter: DiagnosticReporter,
        downloadId: String,
        routeContext: DownloadRouteContext,
        snapshot: DownloadAttemptSnapshot,
        error: Throwable,
    ) {
        val httpStatus = extractHttpStatus(error, snapshot.httpStatus)
        val kind = classifyFailure(error, httpStatus)
        reporter.report(
            SchedulingFallbackEvent(
                fallbackKind = KIND_ROUTE_FAILOVER,
                severity = DiagnosticSeverity.WARN,
                outcome = "failover",
                host = sanitizeHost(snapshot.lastHost),
                detailCode = kind.wireName,
                operationId = "dl:$downloadId",
                stage = "download-route",
                extraData = buildTransferExtraData(routeContext, snapshot, kind, httpStatus, error),
            ),
        )
    }

    @Suppress("LongParameterList")
    fun reportTransferFailed(
        reporter: DiagnosticReporter,
        downloadId: String,
        routeContext: DownloadRouteContext,
        snapshot: DownloadAttemptSnapshot,
        error: Throwable,
        failureKindOverride: DownloadFailureKind? = null,
    ) {
        val httpStatus = extractHttpStatus(error, snapshot.httpStatus)
        val kind = failureKindOverride ?: classifyFailure(error, httpStatus)
        reporter.report(
            SchedulingFallbackEvent(
                fallbackKind = KIND_TRANSFER_FAILED,
                severity = DiagnosticSeverity.ERROR,
                outcome = "failed",
                host = sanitizeHost(snapshot.lastHost),
                detailCode = kind.wireName,
                operationId = "dl:$downloadId",
                stage = "download-transfer",
                extraData = buildTransferExtraData(routeContext, snapshot, kind, httpStatus, error),
            ),
        )
    }

    @Suppress("LongParameterList")
    fun reportExternalDirectoryFallback(
        reporter: DiagnosticReporter,
        downloadId: String,
        fromDir: File,
        internalDir: File,
        reason: String,
        error: Throwable?,
    ) {
        reporter.report(
            SchedulingFallbackEvent(
                fallbackKind = DownloadDirectoryFallbackKinds.EXTERNAL_DIR_FALLBACK,
                severity = DiagnosticSeverity.WARN,
                outcome = "recovered",
                detailCode = FailureCode.InsufficientStorage.wireName,
                operationId = "dl:$downloadId",
                stage = "download-local-dir-fallback",
                extraData =
                    buildMap {
                        put("fromDir", fromDir.absolutePath)
                        put("toDir", internalDir.absolutePath)
                        put("reason", reason)
                        error?.message?.let { put("error", sanitizeSummary(it)) }
                    },
            ),
        )
    }

    fun reportLocalDirectoryUnavailable(
        reporter: DiagnosticReporter,
        downloadId: String,
        targetDir: File,
        error: Throwable?,
        internalFallbackActive: Boolean? = null,
    ) {
        reporter.report(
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
                        error?.let { put("error", sanitizeSummary(it.message ?: it::class.simpleName.orEmpty())) }
                        internalFallbackActive?.let { put("internalFallbackActive", it.toString()) }
                    },
            ),
        )
    }

    fun localDirectoryFailure(
        targetDir: File,
        cause: Throwable?,
    ): DownloadFailureException =
        DownloadFailureException(
            failureCode = FailureCode.InsufficientStorage,
            targetDirectoryUnavailable = true,
            message = "Download local directory unavailable: ${targetDir.absolutePath}",
            cause = cause,
        )

    @Suppress("ThrowsCount", "ReturnCount")
    fun resolveAttemptTargetDir(
        request: DownloadTransferRequest,
        reporter: DiagnosticReporter,
    ): File {
        val fallback = request.directoryFallback
        if (!request.isDefaultTargetDir || fallback == null) {
            if (!DownloadDirectorySupport.ensureWritableDirectory(request.targetDir)) {
                reportLocalDirectoryUnavailable(reporter, request.downloadId, request.targetDir, null, null)
                throw localDirectoryFailure(request.targetDir, null)
            }
            return request.targetDir
        }
        val internal = fallback.internalDirectory()
        var dir = if (fallback.isInternalFallbackActive()) internal else fallback.resolveDefaultDirectory()
        if (!fallback.isInternalFallbackActive() && dir.absolutePath == internal.absolutePath) {
            fallback.activateInternalFallback()
            reportExternalDirectoryFallback(reporter, request.downloadId, dir, internal, "external_unavailable", null)
            dir = internal
        }
        if (DownloadDirectorySupport.ensureWritableDirectory(dir)) return dir
        if (!fallback.isInternalFallbackActive()) {
            fallback.activateInternalFallback()
            reportExternalDirectoryFallback(reporter, request.downloadId, dir, internal, "external_unwritable", null)
            if (DownloadDirectorySupport.ensureWritableDirectory(internal)) return internal
            reportLocalDirectoryUnavailable(reporter, request.downloadId, internal, null, fallback.isInternalFallbackActive())
            throw localDirectoryFailure(internal, null)
        }
        reportLocalDirectoryUnavailable(reporter, request.downloadId, dir, null, fallback.isInternalFallbackActive())
        throw localDirectoryFailure(dir, null)
    }

    private fun buildTransferExtraData(
        routeContext: DownloadRouteContext,
        snapshot: DownloadAttemptSnapshot,
        kind: DownloadFailureKind,
        httpStatus: Int?,
        error: Throwable,
    ): Map<String, String> =
        buildMap {
            put("routingMode", routeContext.routingMode)
            put("enabledPool", routeContext.enabledPool)
            put("activeRoute", routeContext.activeRoute)
            put("hopIndex", routeContext.hopIndex.toString())
            put("routeCount", routeContext.routeCount.toString())
            put("host", sanitizeHost(snapshot.lastHost))
            put("proxyMode", routeContext.proxyMode)
            put("resumeFrom", snapshot.resumeFrom.toString())
            put("bytesReceived", snapshot.bytesReceived.toString())
            put("failureKind", kind.wireName)
            put("httpStatus", httpStatus?.toString() ?: "")
            put("exceptionClass", error::class.simpleName ?: error::class.java.simpleName)
            put("summary", sanitizeSummary(error.message ?: error::class.simpleName))
        }

    private fun causalChain(error: Throwable): List<Throwable> {
        val result = ArrayList<Throwable>(INITIAL_CAUSE_CAPACITY)
        var cursor: Throwable? = error
        while (cursor != null && result.size < MAX_CAUSE_DEPTH && result.none { it === cursor }) {
            result += cursor
            cursor = cursor.cause
        }
        return result
    }
}
