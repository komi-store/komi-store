package zed.rainxch.core.data.mirror

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.MirrorStatus
import zed.rainxch.core.domain.model.mirror.MirrorType
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.io.IOException

data class ResolvedRoute(
    val id: String,
    val displayName: String,
    val urlTemplate: String?,
    val primaryHost: String,
    val healthHosts: List<String>,
) {
    val isDirect: Boolean get() = id == MirrorConfig.DIRECT_ID
    val isMirror: Boolean get() = !isDirect
}

data class RoutePlanSnapshot(
    val preference: MirrorPreference = MirrorPreference.DirectOnly,
    val catalog: List<MirrorConfig> = BundledMirrors.ALL,
    val customTemplate: String = "",
    val measuredLatencies: Map<String, Int> = emptyMap(),
    val preferredFirstId: String? = null,
) {
    fun routingModeWireName(): String =
        when (preference) {
            MirrorPreference.DirectOnly -> "direct_only"
            is MirrorPreference.AutoPool -> "auto_pool"
            is MirrorPreference.PinnedSingle -> "pinned_single"
        }

    fun enabledPoolWireLabel(): String =
        when (preference) {
            MirrorPreference.DirectOnly -> MirrorConfig.DIRECT_ID
            is MirrorPreference.PinnedSingle -> preference.id
            is MirrorPreference.AutoPool -> preference.enabledIds.sorted().joinToString(",")
        }

    internal fun routingSignature(): RoutingSignature {
        val activeCatalog = catalog.map { Triple(it.id, it.urlTemplate, it.trafficKinds) }
        return RoutingSignature(
            preference = preference,
            customTemplate = customTemplate.trim(),
            catalogRoutes = activeCatalog,
            preferredFirstId = preferredFirstId,
        )
    }

    internal data class RoutingSignature(
        val preference: MirrorPreference,
        val customTemplate: String,
        val catalogRoutes: List<Triple<String, String?, Set<TrafficKind>>>,
        val preferredFirstId: String? = null,
    )
}

@Suppress("TooManyFunctions")
object RouteSelector {
    private const val GITHUB_HOST = "github.com"
    private const val GITHUB_OBJECTS_HOST = "objects.githubusercontent.com"
    private const val RAW_GITHUB_HOST = "raw.githubusercontent.com"
    private const val CUSTOM_DISPLAY_NAME = "Custom mirror"
    private const val HTTP_NOT_FOUND = 404
    private const val HTTP_GONE = 410
    const val INTERMEDIATE_HOP_TTFB_MS = 5_000L
    const val FINAL_README_HOP_TTFB_MS = 10_000L
    private const val SLOW_HOP_HINT_MS = 2_500L

    fun directRouteForUrl(url: String): ResolvedRoute {
        val host = MirrorRewriter.extractHost(url, GITHUB_HOST)
        return ResolvedRoute(
            id = MirrorConfig.DIRECT_ID,
            displayName = "Direct",
            urlTemplate = null,
            primaryHost = host,
            healthHosts = listOf(host),
        )
    }

    fun directRoute(kind: TrafficKind): ResolvedRoute =
        when (kind) {
            TrafficKind.RELEASE_ASSET -> {
                ResolvedRoute(
                    id = MirrorConfig.DIRECT_ID,
                    displayName = "Direct GitHub",
                    urlTemplate = null,
                    primaryHost = GITHUB_HOST,
                    healthHosts = listOf(GITHUB_HOST, GITHUB_OBJECTS_HOST),
                )
            }

            TrafficKind.RAW_FILE -> {
                ResolvedRoute(
                    id = MirrorConfig.DIRECT_ID,
                    displayName = "Direct GitHub",
                    urlTemplate = null,
                    primaryHost = RAW_GITHUB_HOST,
                    healthHosts = listOf(RAW_GITHUB_HOST),
                )
            }
        }

    fun effectiveCatalog(
        catalog: List<MirrorConfig>,
        customTemplate: String,
        customDisplayName: String = CUSTOM_DISPLAY_NAME,
    ): List<MirrorConfig> {
        val base = catalog.ifEmpty { BundledMirrors.ALL }.withBundledDirect().filterNot { it.id == MirrorConfig.CUSTOM_ID }
        val trimmed = customTemplate.trim()
        val kinds =
            if (trimmed.isEmpty() || MirrorRewriter.validateCustomTemplate(trimmed) != null) {
                emptySet()
            } else {
                MirrorRewriter.supportedTrafficKinds(trimmed)
            }
        return if (kinds.isEmpty()) {
            base
        } else {
            base +
                MirrorConfig(
                    id = MirrorConfig.CUSTOM_ID,
                    name = customDisplayName,
                    urlTemplate = trimmed,
                    type = MirrorType.COMMUNITY,
                    status = MirrorStatus.OK,
                    latencyMs = null,
                    lastCheckedAt = null,
                    trafficKinds = kinds,
                )
        }
    }

    fun defaultAutoPoolIds(
        catalog: List<MirrorConfig>,
        customTemplate: String,
        previousMirrorId: String? = null,
    ): Set<String> {
        val validIds = effectiveCatalog(catalog, customTemplate).mapTo(HashSet()) { it.id }
        return buildSet {
            val prev = previousMirrorId?.trim()?.takeIf { it.isNotEmpty() && it != MirrorConfig.DIRECT_ID && it in validIds }
            if (prev != null) add(prev)
            add(MirrorConfig.DIRECT_ID)
        }
    }

    fun hasValidReleaseAssetRoute(
        preference: MirrorPreference,
        catalog: List<MirrorConfig>,
        customTemplate: String,
    ): Boolean {
        val effective = effectiveCatalog(catalog, customTemplate)
        return when (preference) {
            MirrorPreference.DirectOnly -> {
                true
            }

            is MirrorPreference.PinnedSingle -> {
                effective.any { it.id == preference.id && TrafficKind.RELEASE_ASSET in it.trafficKinds }
            }

            is MirrorPreference.AutoPool -> {
                effective.any { it.id in preference.enabledIds && TrafficKind.RELEASE_ASSET in it.trafficKinds }
            }
        }
    }

    @Suppress("UnusedParameter")
    fun effectiveProbeIds(
        preference: MirrorPreference,
        catalog: List<MirrorConfig>,
        customTemplate: String,
    ): Set<String> = effectiveCatalog(catalog, customTemplate).mapTo(LinkedHashSet()) { it.id }

    fun compileAllowedRoutes(
        snapshot: RoutePlanSnapshot,
        kind: TrafficKind,
        gateway: NetworkGateway? = null,
        stickyRouteId: String? = null,
        degradedRouteIds: Set<String> = emptySet(),
    ): List<ResolvedRoute> {
        val effective = effectiveCatalog(snapshot.catalog, snapshot.customTemplate)
        return when (val pref = snapshot.preference) {
            MirrorPreference.DirectOnly -> {
                listOf(directRoute(kind))
            }

            is MirrorPreference.PinnedSingle -> {
                compilePinnedRoute(effective, pref, kind, degradedRouteIds)
            }

            is MirrorPreference.AutoPool -> {
                compileAutoPoolRoutes(effective, snapshot, pref.enabledIds, kind, gateway, stickyRouteId, degradedRouteIds)
            }
        }
    }

    private fun compilePinnedRoute(
        effective: List<MirrorConfig>,
        pref: MirrorPreference.PinnedSingle,
        kind: TrafficKind,
        degradedRouteIds: Set<String>,
    ): List<ResolvedRoute> {
        val resolved = effective.firstOrNull { it.id == pref.id }?.let { toResolvedRoute(it, kind) }
        val direct = directRoute(kind)
        return when {
            resolved == null && kind == TrafficKind.RELEASE_ASSET && !pref.onlyThisMirror -> {
                listOf(direct)
            }

            resolved == null -> {
                emptyList()
            }

            pref.onlyThisMirror || resolved.isDirect -> {
                listOf(resolved)
            }

            resolved.id in degradedRouteIds && direct.id !in degradedRouteIds -> {
                listOf(direct, resolved)
            }

            else -> {
                listOf(resolved, direct)
            }
        }
    }

    @Suppress("LongParameterList")
    private fun compileAutoPoolRoutes(
        effective: List<MirrorConfig>,
        snapshot: RoutePlanSnapshot,
        enabledIds: Set<String>,
        kind: TrafficKind,
        gateway: NetworkGateway?,
        stickyRouteId: String?,
        degradedRouteIds: Set<String>,
    ): List<ResolvedRoute> {
        val hasMeasuredLatencies = snapshot.measuredLatencies.isNotEmpty()
        val ranked =
            effective
                .asSequence()
                .withIndex()
                .filter { (_, cfg) -> cfg.id in enabledIds }
                .mapNotNull { (idx, cfg) ->
                    toResolvedRoute(cfg, kind)?.let { route ->
                        val healthy = isRouteHealthy(route, gateway) && route.id !in degradedRouteIds
                        val tier = routeTier(route.id, stickyRouteId, healthy)
                        val unmeasuredPriority =
                            if (hasMeasuredLatencies) {
                                0
                            } else {
                                unmeasuredRoutePriority(route, snapshot.preferredFirstId)
                            }
                        // Ignore server-side remote latency measurements; rank only by local probes.
                        val latency = snapshot.measuredLatencies[route.id] ?: Int.MAX_VALUE
                        RankedRoute(
                            route = route,
                            tier = tier,
                            unmeasuredPriority = unmeasuredPriority,
                            latency = latency,
                            order = idx,
                        )
                    }
                }.sortedWith(compareBy<RankedRoute>({ it.tier }, { it.unmeasuredPriority }, { it.latency }, { it.order }))
                .map { it.route }
                .toList()
        return when {
            ranked.isNotEmpty() -> ranked
            kind == TrafficKind.RELEASE_ASSET -> listOf(directRoute(kind))
            else -> emptyList()
        }
    }

    private fun unmeasuredRoutePriority(
        route: ResolvedRoute,
        preferredFirstId: String?,
    ): Int =
        when {
            preferredFirstId != null && route.id == preferredFirstId -> 0
            route.isDirect -> 1
            else -> 2
        }

    private fun routeTier(
        routeId: String,
        stickyRouteId: String?,
        healthy: Boolean,
    ): Int =
        when {
            routeId == stickyRouteId && healthy -> 0
            healthy -> 1
            else -> 2
        }

    @Suppress("LongParameterList", "TooGenericExceptionCaught", "ReturnCount")
    internal suspend fun <T> executeRawGithubHttp(
        runner: GatewayNetworkRunner,
        gateway: NetworkGateway?,
        rawUrl: String,
        sourcePrefix: String,
        owner: String,
        operationId: String,
        source: NetworkSource,
        trafficClass: NetworkTrafficClass,
        demand: TaskDemand,
        userInitiated: Boolean,
        request: suspend (String) -> HttpStatement,
        decode: suspend (HttpResponse) -> T,
        finalHopTimeoutMs: Long = FINAL_README_HOP_TTFB_MS,
        requestWithTimeout: (suspend (String, Long) -> HttpStatement)? = null,
    ): T {
        if (MirrorRewriter.classify(rawUrl) != TrafficKind.RAW_FILE) {
            return executeNonRawHostHttp(
                runner,
                rawUrl,
                sourcePrefix,
                owner,
                operationId,
                source,
                trafficClass,
                demand,
                userInitiated,
                finalHopTimeoutMs,
                requestWithTimeout,
                request,
                decode,
            )
        }
        ProxyManager.awaitRoutePlanReady()
        val routes = ProxyManager.allowedRoutes(TrafficKind.RAW_FILE, gateway)
        if (routes.isEmpty()) throw IOException("No allowed RAW_FILE route for $rawUrl")
        var lastError: Throwable? = null
        for (hopIndex in routes.indices) {
            val hasNext = hopIndex < routes.lastIndex
            val hopTimeoutMs = if (hasNext) INTERMEDIATE_HOP_TTFB_MS else finalHopTimeoutMs
            val hopResult =
                runRawRouteAttempt(
                    runner = runner,
                    rawUrl = rawUrl,
                    route = routes[hopIndex],
                    hopIndex = hopIndex,
                    hasNext = hasNext,
                    hopTimeoutMs = hopTimeoutMs,
                    sourcePrefix = sourcePrefix,
                    owner = owner,
                    operationId = operationId,
                    source = source,
                    trafficClass = trafficClass,
                    demand = demand,
                    userInitiated = userInitiated,
                    request = { targetUrl -> requestWithTimeout?.invoke(targetUrl, hopTimeoutMs) ?: request(targetUrl) },
                    decode = decode,
                )
            when (hopResult) {
                is RawHopOutcome.Completed -> return hopResult.value
                is RawHopOutcome.Failed -> lastError = hopResult.error
                RawHopOutcome.Failover -> Unit
            }
        }
        throw lastError ?: IOException("RAW_FILE routes exhausted for $rawUrl")
    }

    @Suppress("LongParameterList")
    private suspend fun <T> executeNonRawHostHttp(
        runner: GatewayNetworkRunner,
        rawUrl: String,
        sourcePrefix: String,
        owner: String,
        operationId: String,
        source: NetworkSource,
        trafficClass: NetworkTrafficClass,
        demand: TaskDemand,
        userInitiated: Boolean,
        finalHopTimeoutMs: Long,
        requestWithTimeout: (suspend (String, Long) -> HttpStatement)?,
        request: suspend (String) -> HttpStatement,
        decode: suspend (HttpResponse) -> T,
    ): T {
        val host = MirrorRewriter.extractHost(rawUrl, RAW_GITHUB_HOST)
        val directTimeout = finalHopTimeoutMs.coerceAtLeast(INTERMEDIATE_HOP_TTFB_MS)
        return runner.runHostHttp(
            host = host,
            credentialGroup = "$sourcePrefix:$host",
            sourceKey = "$sourcePrefix:$host",
            owner = owner,
            operationId = operationId,
            source = source,
            trafficClass = trafficClass,
            demand = demand,
            userInitiated = userInitiated,
            request = { (requestWithTimeout?.invoke(rawUrl, directTimeout) ?: request(rawUrl)).execute() },
            decode = decode,
        )
    }

    @Suppress("LongParameterList", "TooGenericExceptionCaught")
    private suspend fun <T> runRawRouteAttempt(
        runner: GatewayNetworkRunner,
        rawUrl: String,
        route: ResolvedRoute,
        hopIndex: Int,
        hasNext: Boolean,
        hopTimeoutMs: Long,
        sourcePrefix: String,
        owner: String,
        operationId: String,
        source: NetworkSource,
        trafficClass: NetworkTrafficClass,
        demand: TaskDemand,
        userInitiated: Boolean,
        request: suspend (String) -> HttpStatement,
        decode: suspend (HttpResponse) -> T,
    ): RawHopOutcome<T> {
        val targetUrl = route.urlTemplate?.let { MirrorRewriter.rewrite(rawUrl, it) } ?: rawUrl
        val egress =
            NetworkEgress(
                host = route.primaryHost,
                credentialGroup = "$sourcePrefix:${route.primaryHost}",
                trafficClass = trafficClass,
                source = source,
                sourceKey = "$sourcePrefix:${route.primaryHost}",
            )
        val context =
            NetworkAttemptContext(
                operationId = operationId,
                owner = owner,
                attemptId = "raw-hop-$hopIndex-${route.id}",
                demand = demand,
                userInitiated = userInitiated,
                hasNextHop = hasNext,
            )
        return try {
            executeSingleRawHop(runner, route, hasNext, hopTimeoutMs, egress, context, targetUrl, request, decode)
        } catch (e: CancellationException) {
            throw e
        } catch (error: Throwable) {
            ProxyManager.markRouteDegraded(TrafficKind.RAW_FILE, route.id)
            if (!hasNext) throw error
            RawHopOutcome.Failed(error)
        }
    }

    @Suppress("LongParameterList")
    private suspend fun <T> executeSingleRawHop(
        runner: GatewayNetworkRunner,
        route: ResolvedRoute,
        hasNext: Boolean,
        hopTimeoutMs: Long,
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        targetUrl: String,
        request: suspend (String) -> HttpStatement,
        decode: suspend (HttpResponse) -> T,
    ): RawHopOutcome<T> {
        var capturedSignal: AdapterSignal = AdapterSignal.Ok
        return runner.execute(
            egress = egress,
            context = context,
            classifyResult = { capturedSignal },
        ) {
            coroutineScope {
                val slowHint =
                    if (hasNext) {
                        launch {
                            delay(SLOW_HOP_HINT_MS)
                            ProxyManager.markRouteDegraded(TrafficKind.RAW_FILE, route.id)
                        }
                    } else {
                        null
                    }
                val answered = CompletableDeferred<Unit>()
                val hop =
                    async {
                        try {
                            request(targetUrl).execute { response ->
                                slowHint?.cancel()
                                answered.complete(Unit)
                                capturedSignal = classifyRawHopSignal(response, route)
                                resolveRawResponse(response, route, hasNext, decode)
                            }
                        } finally {
                            answered.complete(Unit)
                        }
                    }
                // An IOException on purpose: a TimeoutCancellationException reads as a cancel and skips the next route.
                // Only the wait for the answer is limited, a slow file that keeps moving is not.
                if (withTimeoutOrNull(hopTimeoutMs) { answered.await() } == null) {
                    throw IOException("No answer from ${route.primaryHost} within ${hopTimeoutMs}ms")
                }
                hop.await()
            }
        }
    }

    private suspend fun <T> resolveRawResponse(
        response: HttpResponse,
        route: ResolvedRoute,
        hasNext: Boolean,
        decode: suspend (HttpResponse) -> T,
    ): RawHopOutcome<T> {
        val status = response.status.value
        return when {
            response.status.isSuccess() -> {
                val decoded = decode(response)
                ProxyManager.markRouteSucceeded(TrafficKind.RAW_FILE, route.id)
                RawHopOutcome.Completed(decoded)
            }

            (status == HTTP_NOT_FOUND || status == HTTP_GONE) && route.isDirect -> {
                RawHopOutcome.Completed(decode(response))
            }

            hasNext -> {
                ProxyManager.markRouteDegraded(TrafficKind.RAW_FILE, route.id)
                RawHopOutcome.Failover
            }

            else -> {
                ProxyManager.markRouteDegraded(TrafficKind.RAW_FILE, route.id)
                RawHopOutcome.Completed(decode(response))
            }
        }
    }

    private fun classifyRawHopSignal(
        response: HttpResponse,
        route: ResolvedRoute,
    ): AdapterSignal {
        val status = response.status.value
        if (status == HTTP_NOT_FOUND || status == HTTP_GONE) {
            return if (route.isMirror) {
                AdapterSignal.SoftGlitch("mirrorRawMiss")
            } else {
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.TargetNotFound)
            }
        }
        return GatewayNetworkRunner.classifyHttpResponseSignal(response)
    }

    private fun toResolvedRoute(
        config: MirrorConfig,
        kind: TrafficKind,
    ): ResolvedRoute? =
        when {
            kind !in config.trafficKinds -> {
                null
            }

            config.id == MirrorConfig.DIRECT_ID -> {
                directRoute(kind)
            }

            else -> {
                val template = config.urlTemplate?.trim()?.takeIf { it.isNotEmpty() }
                val host = template?.let { MirrorRewriter.extractHost(it, "") }?.takeIf { it.isNotBlank() }
                if (template != null && host != null) {
                    ResolvedRoute(
                        id = config.id,
                        displayName = config.name,
                        urlTemplate = template,
                        primaryHost = host,
                        healthHosts = listOf(host),
                    )
                } else {
                    null
                }
            }
        }

    private fun isRouteHealthy(
        route: ResolvedRoute,
        gateway: NetworkGateway?,
    ): Boolean {
        if (gateway == null) return true
        return route.healthHosts.all { host -> gateway.effectiveCapForSource(host, host) > 0 }
    }

    private data class RankedRoute(
        val route: ResolvedRoute,
        val tier: Int,
        val unmeasuredPriority: Int,
        val latency: Int,
        val order: Int,
    )

    private sealed interface RawHopOutcome<out T> {
        data class Completed<T>(
            val value: T,
        ) : RawHopOutcome<T>

        data class Failed(
            val error: Throwable,
        ) : RawHopOutcome<Nothing>

        data object Failover : RawHopOutcome<Nothing>
    }
}
