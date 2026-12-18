package zed.rainxch.core.data.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.mirror.BundledMirrors
import zed.rainxch.core.data.mirror.ResolvedRoute
import zed.rainxch.core.data.mirror.RoutePlanSnapshot
import zed.rainxch.core.data.mirror.RouteSelector
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.repository.MirrorRepository
import zed.rainxch.core.domain.repository.ProxyRepository
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.Volatile

@Suppress("TooManyFunctions")
object ProxyManager {
    const val REASON_PROXY_CHANGED = "proxyChanged"
    const val REASON_MIRROR_CHANGED = "mirrorChanged"
    const val REASON_PROXY_BOOTSTRAP = "proxyBootstrap"
    private const val DEFAULT_ROUTE_PLAN_READY_TIMEOUT_MS = 3_000L

    private val flows: Map<ProxyScope, MutableStateFlow<ProxyConfig>> =
        ProxyScope.entries.associateWith { MutableStateFlow<ProxyConfig>(ProxyConfig.System) }

    private val _routePlanFlow = MutableStateFlow(RoutePlanSnapshot())
    val routePlanFlow: StateFlow<RoutePlanSnapshot> = _routePlanFlow.asStateFlow()
    private val routePlanSeededState = MutableStateFlow(false)

    private val stickyRouteByKind = ConcurrentHashMap<TrafficKind, String>()

    private val networkChangeSignalState = MutableStateFlow(0L)
    internal val networkChangeSignal: StateFlow<Long> = networkChangeSignalState.asStateFlow()

    @Volatile
    private var networkChangeReason: String = REASON_PROXY_CHANGED
    internal val lastNetworkChangeReason: String get() = networkChangeReason

    @Volatile
    private var mirrorCollectorJob: Job? = null

    private val seedMutex = Mutex()

    @Volatile private var seedJob: Job? = null

    data class TestSnapshot(
        val proxyConfigs: Map<ProxyScope, ProxyConfig>,
        val routePlan: RoutePlanSnapshot,
    )

    fun configFlow(scope: ProxyScope): StateFlow<ProxyConfig> = flows.getValue(scope).asStateFlow()

    fun bootstrap(
        repository: ProxyRepository,
        appScope: CoroutineScope,
    ) {
        if (seedJob != null) return
        appScope.launch {
            seedMutex.withLock {
                if (seedJob != null) return@withLock
                val job =
                    launch {
                        val persisted =
                            ProxyScope.entries.associateWith { scope ->
                                runCatching { repository.getProxyConfig(scope).first() }.getOrNull()
                            }
                        var changed = false
                        ProxyScope.entries.forEach { scope ->
                            val cfg = persisted[scope] ?: return@forEach
                            val flow = flows.getValue(scope)
                            if (flow.value != cfg) {
                                flow.value = cfg
                                changed = true
                            }
                        }
                        if (changed) bumpNetworkChangeSignal(REASON_PROXY_BOOTSTRAP)
                    }
                seedJob = job
                job.invokeOnCompletion { if (seedJob === job) seedJob = null }
            }
        }
    }

    fun currentConfig(scope: ProxyScope): ProxyConfig = flows.getValue(scope).value

    fun setConfig(
        scope: ProxyScope,
        config: ProxyConfig,
    ) {
        val flow = flows.getValue(scope)
        if (flow.value == config) return
        flow.value = config
        bumpNetworkChangeSignal(REASON_PROXY_CHANGED)
    }

    fun currentRoutePlanSnapshot(): RoutePlanSnapshot = _routePlanFlow.value

    fun allowedRoutes(
        kind: TrafficKind,
        gateway: NetworkGateway? = null,
    ): List<ResolvedRoute> =
        RouteSelector.compileAllowedRoutes(
            snapshot = _routePlanFlow.value,
            kind = kind,
            gateway = gateway,
            stickyRouteId = stickyRouteByKind[kind],
        )

    fun isDirectAllowed(
        kind: TrafficKind,
        gateway: NetworkGateway? = null,
    ): Boolean = allowedRoutes(kind, gateway).any { it.isDirect }

    fun hasActiveMirrorRoute(
        kind: TrafficKind,
        gateway: NetworkGateway? = null,
    ): Boolean = allowedRoutes(kind, gateway).any { it.isMirror }

    fun markRouteSucceeded(
        kind: TrafficKind,
        routeId: String,
    ) {
        stickyRouteByKind[kind] = routeId
    }

    fun clearStickyRoute(
        kind: TrafficKind,
        expectedRouteId: String? = null,
    ) {
        if (expectedRouteId == null) {
            stickyRouteByKind.remove(kind)
        } else {
            stickyRouteByKind.remove(kind, expectedRouteId)
        }
    }

    internal fun stickyRouteId(kind: TrafficKind): String? = stickyRouteByKind[kind]

    suspend fun awaitRoutePlanReady(timeoutMs: Long = DEFAULT_ROUTE_PLAN_READY_TIMEOUT_MS) {
        if (routePlanSeededState.value || mirrorCollectorJob?.isActive != true) return
        withTimeoutOrNull(timeoutMs) {
            routePlanSeededState.first { it }
        }
    }

    internal fun setRoutePlan(snapshot: RoutePlanSnapshot) {
        val previous = _routePlanFlow.value
        if (previous == snapshot) {
            routePlanSeededState.value = true
            return
        }
        val routingChanged = previous.routingSignature() != snapshot.routingSignature()
        _routePlanFlow.value = snapshot
        if (routingChanged) {
            stickyRouteByKind.clear()
        }
        routePlanSeededState.value = true
        if (routingChanged) {
            bumpNetworkChangeSignal(REASON_MIRROR_CHANGED)
        }
    }

    internal fun captureTestSnapshot(): TestSnapshot =
        TestSnapshot(
            proxyConfigs = ProxyScope.entries.associateWith { currentConfig(it) },
            routePlan = _routePlanFlow.value,
        )

    internal fun restoreTestSnapshot(snapshot: TestSnapshot) {
        mirrorCollectorJob?.cancel()
        mirrorCollectorJob = null
        routePlanSeededState.value = false
        ProxyScope.entries.forEach { scope ->
            val target = snapshot.proxyConfigs[scope] ?: ProxyConfig.System
            flows.getValue(scope).value = target
        }
        _routePlanFlow.value = snapshot.routePlan
        stickyRouteByKind.clear()
    }

    private fun bumpNetworkChangeSignal(reason: String) {
        networkChangeReason = reason
        networkChangeSignalState.update { it + 1L }
    }

    internal fun proxyTypeSummary(): String =
        ProxyScope.entries.joinToString(",") { scope ->
            val type =
                when (currentConfig(scope)) {
                    ProxyConfig.None -> "none"
                    ProxyConfig.System -> "system"
                    is ProxyConfig.Http -> "http"
                    is ProxyConfig.Socks -> "socks"
                }
            "${scope.name.lowercase()}=$type"
        }

    fun startMirrorCollector(
        repository: MirrorRepository,
        scope: CoroutineScope,
    ) {
        if (mirrorCollectorJob?.isActive == true) return
        routePlanSeededState.value = false
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                combine(
                    repository.observePreference(),
                    repository.observeCatalog(),
                    repository.observeCustomTemplate(),
                    repository.observeMeasuredLatencies(),
                ) { pref, catalog, customTemplate, measuredLatencies ->
                    RoutePlanSnapshot(
                        preference = pref,
                        catalog = catalog.ifEmpty { BundledMirrors.ALL },
                        customTemplate = customTemplate,
                        measuredLatencies = measuredLatencies,
                    )
                }.collect { plan ->
                    if (currentCoroutineContext().isActive) {
                        setRoutePlan(plan)
                    }
                }
            }
        mirrorCollectorJob = job
        job.invokeOnCompletion {
            if (mirrorCollectorJob === job) {
                mirrorCollectorJob = null
                routePlanSeededState.value = true
            }
        }
        job.start()
    }

    fun bootstrapMirror(
        repository: MirrorRepository,
        scope: CoroutineScope,
    ) {
        startMirrorCollector(repository, scope)
    }
}
