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
import zed.rainxch.core.data.mirror.RouteSelector
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.MirrorRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.system.MultiSourceDownloader
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class MultiSourceDownloaderImpl(
    private val downloader: Downloader,
    private val gateway: NetworkGateway? = null,
    private val diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
    private val mirrorRepository: MirrorRepository? = null,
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
            val plan = resolveDownloadPlan(githubUrl)
            val downloadId = suggestedFileName ?: githubUrl.substringAfterLast('/').substringBefore('?').ifBlank { "asset" }
            var lastError: Throwable? = null
            val mirrorGone = MirrorGoneTracker(plan.isGithubReleaseAsset && plan.routes.all { it.isMirror })
            for (hopIndex in plan.routes.indices) {
                val route = plan.routes[hopIndex]
                val hasNextRoute = hopIndex < plan.routes.lastIndex
                val targetUrl = rewriteIfReleaseAsset(githubUrl, route, plan.isGithubReleaseAsset)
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
                        hasNextRoute = hasNextRoute,
                    ).collect { send(it) }
                    if (plan.isGithubReleaseAsset) ProxyManager.markRouteSucceeded(TrafficKind.RELEASE_ASSET, route.id)
                    return@channelFlow
                } catch (e: CancellationException) {
                    throw e
                } catch (gone: AssetSourceGoneException) {
                    val effective =
                        if (route.isMirror) {
                            AssetSourceGoneException(gone.statusCode, gone.message.orEmpty(), FailureCode.MirrorFailed)
                        } else {
                            gone
                        }
                    lastError = effective
                    handleRouteFailure(plan.snapshot, plan.routes, route, hopIndex, downloadId, attemptSnapshot, effective, route.isDirect)
                } catch (t: Throwable) {
                    val effective = mirrorGone.resolve(t, attemptSnapshot?.httpStatus, hasNextRoute)
                    lastError = effective
                    handleRouteFailure(
                        snapshot = plan.snapshot,
                        routes = plan.routes,
                        route = route,
                        hopIndex = hopIndex,
                        downloadId = downloadId,
                        attemptSnapshot = attemptSnapshot,
                        error = effective,
                        isDirectGone = false,
                    )
                }
            }
            throw lastError ?: IOException("All allowed download routes exhausted for $githubUrl")
        }.flowOn(Dispatchers.IO)

    private data class ResolvedDownloadPlan(
        val isGithubReleaseAsset: Boolean,
        val snapshot: RoutePlanSnapshot,
        val routes: List<ResolvedRoute>,
    )

    private class MirrorGoneTracker(
        private var allMirrorsNotFound: Boolean,
    ) {
        private var lastGoneCode: Int? = null

        fun resolve(
            error: Throwable,
            capturedStatus: Int?,
            hasNextRoute: Boolean,
        ): Throwable {
            val statusCode = DownloadDiagnostics.extractHttpStatus(error, capturedStatus)
            if (statusCode == HTTP_NOT_FOUND || statusCode == HTTP_GONE) {
                lastGoneCode = statusCode
            } else {
                allMirrorsNotFound = false
            }
            val code = lastGoneCode
            return if (!hasNextRoute && allMirrorsNotFound && code != null) {
                AssetSourceGoneException(code, failureCode = FailureCode.MirrorFailed)
            } else {
                error
            }
        }
    }

    private suspend fun resolveDownloadPlan(githubUrl: String): ResolvedDownloadPlan {
        val isGithubReleaseAsset = MirrorRewriter.classify(githubUrl) == TrafficKind.RELEASE_ASSET
        val snapshot: RoutePlanSnapshot
        val routes: List<ResolvedRoute>
        if (!isGithubReleaseAsset) {
            snapshot = RoutePlanSnapshot()
            routes = listOf(RouteSelector.directRouteForUrl(githubUrl))
        } else {
            ProxyManager.awaitRoutePlanReady()
            snapshot = ProxyManager.currentRoutePlanSnapshot()
            routes = appendAutoPoolDirectFallbackIfChecked(snapshot, ProxyManager.allowedRoutes(TrafficKind.RELEASE_ASSET, gateway))
        }
        if (routes.isEmpty()) throw IOException("No allowed download route for $githubUrl")
        return ResolvedDownloadPlan(isGithubReleaseAsset, snapshot, routes)
    }

    private fun rewriteIfReleaseAsset(
        githubUrl: String,
        route: ResolvedRoute,
        isGithubReleaseAsset: Boolean,
    ): String =
        if (isGithubReleaseAsset) {
            route.urlTemplate?.let { MirrorRewriter.rewrite(githubUrl, it) } ?: githubUrl
        } else {
            githubUrl
        }

    // Only append a final direct GitHub attempt when AutoPool explicitly includes Direct;
    // "Only this mirror" (PinnedSingle with onlyThisMirror=true) or mirror-only AutoPool never hits GitHub.
    // Direct can already stand before the mirrors: there it gets the short limits of a route with a
    // successor, so it is tried once more when all of them failed.
    private fun appendAutoPoolDirectFallbackIfChecked(
        snapshot: RoutePlanSnapshot,
        baseRoutes: List<ResolvedRoute>,
    ): List<ResolvedRoute> {
        val pref = snapshot.preference as? MirrorPreference.AutoPool ?: return baseRoutes
        val directChecked = zed.rainxch.core.domain.model.mirror.MirrorConfig.DIRECT_ID in pref.enabledIds
        return if (directChecked && baseRoutes.lastOrNull()?.isDirect != true) {
            baseRoutes + RouteSelector.directRoute(TrafficKind.RELEASE_ASSET)
        } else {
            baseRoutes
        }
    }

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
        val effectiveSnapshot =
            attemptSnapshot
                ?: DownloadAttemptSnapshot(
                    lastHost = route.primaryHost,
                    resumeFrom = 0L,
                    bytesReceived = 0L,
                    httpStatus = DownloadDiagnostics.extractHttpStatus(error),
                )
        val failureKind = DownloadDiagnostics.classifyFailure(error, effectiveSnapshot.httpStatus)
        if (failureKind != DownloadFailureKind.LocalStorage) {
            ProxyManager.markRouteDegraded(TrafficKind.RELEASE_ASSET, route.id)
            if (route.isMirror) {
                mirrorRepository?.notifyMirrorFailureRefreshIfDue()
            }
        }
        val routeContext =
            DownloadRouteContext(
                routingMode = snapshot.routingModeWireName(),
                enabledPool = snapshot.enabledPoolWireLabel(),
                activeRoute = route.id,
                hopIndex = hopIndex,
                routeCount = routes.size,
                proxyMode = DownloadDiagnostics.currentProxyModeLabel(),
            )
        val isAuthoritativeTerminal = isDirectGone || failureKind == DownloadFailureKind.LocalStorage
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
        hasNextRoute: Boolean,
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
                hasNextRoute = hasNextRoute,
            )
        }
        return if (targetDirSnapshot == null) {
            downloader.download(url, suggestedFileName, bypassMirror = route.isDirect, identity = identity)
        } else {
            downloader.download(url, suggestedFileName, route.isDirect, identity, targetDirSnapshot)
        }
    }

    private companion object {
        const val HTTP_NOT_FOUND = 404
        const val HTTP_GONE = 410
    }
}
