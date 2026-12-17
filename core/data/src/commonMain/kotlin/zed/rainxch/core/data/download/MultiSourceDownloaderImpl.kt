package zed.rainxch.core.data.download

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import zed.rainxch.core.data.mirror.ResolvedRoute
import zed.rainxch.core.data.mirror.RoutePlanSnapshot
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.system.MultiSourceDownloader
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class MultiSourceDownloaderImpl(
    private val downloader: Downloader,
    private val gateway: NetworkGateway? = null,
    private val diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
) : MultiSourceDownloader {
    override fun download(
        githubUrl: String,
        suggestedFileName: String?,
        identity: AssetIdentity?,
    ): Flow<DownloadProgress> =
        download(
            githubUrl = githubUrl,
            suggestedFileName = suggestedFileName,
            identity = identity,
            targetDirSnapshot = null,
        )

    override fun download(
        githubUrl: String,
        suggestedFileName: String?,
        identity: AssetIdentity?,
        targetDirSnapshot: String?,
    ): Flow<DownloadProgress> =
        executeRoutes(
            githubUrl = githubUrl,
            suggestedFileName = suggestedFileName,
            identity = identity,
            targetDirSnapshot = targetDirSnapshot,
        )

    @Suppress("TooGenericExceptionCaught")
    private fun executeRoutes(
        githubUrl: String,
        suggestedFileName: String?,
        identity: AssetIdentity?,
        targetDirSnapshot: String?,
    ): Flow<DownloadProgress> =
        channelFlow {
            ProxyManager.awaitRoutePlanReady()
            val snapshot = ProxyManager.currentRoutePlanSnapshot()
            val routes = ProxyManager.allowedRoutes(TrafficKind.RELEASE_ASSET, gateway)
            if (routes.isEmpty()) {
                throw IOException("No allowed download route for $githubUrl")
            }
            val downloadId = suggestedFileName ?: githubUrl.substringAfterLast('/').substringBefore('?').ifBlank { "asset" }
            var lastError: Throwable? = null
            for (hopIndex in routes.indices) {
                val route = routes[hopIndex]
                val targetUrl = route.urlTemplate?.let { MirrorRewriter.rewrite(githubUrl, it) } ?: githubUrl
                var attemptSnapshot: DownloadAttemptSnapshot? = null
                val sink = DownloadAttemptSink { captured, _ -> attemptSnapshot = captured }
                try {
                    invokeRouteDownloader(
                        url = targetUrl,
                        suggestedFileName = suggestedFileName,
                        route = route,
                        identity = identity,
                        targetDirSnapshot = targetDirSnapshot,
                        attemptSink = sink,
                    ).collect { send(it) }
                    ProxyManager.markRouteSucceeded(TrafficKind.RELEASE_ASSET, route.id)
                    return@channelFlow
                } catch (e: CancellationException) {
                    throw e
                } catch (gone: AssetSourceGoneException) {
                    lastError = gone
                    handleRouteFailure(snapshot, routes, route, hopIndex, downloadId, attemptSnapshot, gone, route.isDirect)
                } catch (t: Throwable) {
                    lastError = t
                    handleRouteFailure(snapshot, routes, route, hopIndex, downloadId, attemptSnapshot, t, isDirectGone = false)
                }
            }
            throw lastError ?: IOException("All allowed download routes exhausted for $githubUrl")
        }.flowOn(Dispatchers.IO)

    @Suppress("LongParameterList")
    private fun handleRouteFailure(
        snapshot: RoutePlanSnapshot,
        routes: List<ResolvedRoute>,
        route: ResolvedRoute,
        hopIndex: Int,
        downloadId: String,
        attemptSnapshot: DownloadAttemptSnapshot?,
        error: Throwable,
        isDirectGone: Boolean,
    ) {
        ProxyManager.clearStickyRoute(TrafficKind.RELEASE_ASSET, route.id)
        val effectiveSnapshot =
            attemptSnapshot
                ?: DownloadAttemptSnapshot(
                    lastHost = route.primaryHost,
                    resumeFrom = 0L,
                    bytesReceived = 0L,
                    httpStatus = DownloadDiagnostics.extractHttpStatus(error),
                )
        val routeContext =
            DownloadRouteContext(
                routingMode = snapshot.routingModeWireName(),
                enabledPool = snapshot.enabledPoolWireLabel(),
                activeRoute = route.id,
                hopIndex = hopIndex,
                routeCount = routes.size,
                proxyMode = DownloadDiagnostics.currentProxyModeLabel(),
            )
        val isAuthoritativeTerminal =
            isDirectGone ||
                DownloadDiagnostics.classifyFailure(error, effectiveSnapshot.httpStatus) ==
                DownloadFailureKind.LocalStorage
        if (!isAuthoritativeTerminal && hopIndex < routes.lastIndex) {
            DownloadDiagnostics.reportRouteFailover(
                reporter = diagnosticReporter,
                downloadId = downloadId,
                routeContext = routeContext,
                snapshot = effectiveSnapshot,
                error = error,
            )
            Logger.w(error) {
                "Download route ${route.id} failed (${hopIndex + 1}/${routes.size}), switching to next candidate"
            }
        } else {
            DownloadDiagnostics.reportTransferFailed(
                reporter = diagnosticReporter,
                downloadId = downloadId,
                routeContext = routeContext,
                snapshot = effectiveSnapshot,
                error = error,
            )
            throw error
        }
    }

    @Suppress("LongParameterList")
    private fun invokeRouteDownloader(
        url: String,
        suggestedFileName: String?,
        route: ResolvedRoute,
        identity: AssetIdentity?,
        targetDirSnapshot: String?,
        attemptSink: DownloadAttemptSink,
    ): Flow<DownloadProgress> {
        val routed = downloader as? RoutedAssetDownloader
        if (routed != null) {
            return routed.downloadRouted(
                url = url,
                suggestedFileName = suggestedFileName,
                bypassMirror = route.isDirect,
                isMirrorAttempt = route.isMirror,
                identity = identity,
                targetDirSnapshot = targetDirSnapshot,
                attemptSink = attemptSink,
            )
        }
        return if (targetDirSnapshot == null) {
            downloader.download(url, suggestedFileName, bypassMirror = route.isDirect, identity = identity)
        } else {
            downloader.download(url, suggestedFileName, route.isDirect, identity, targetDirSnapshot)
        }
    }
}
