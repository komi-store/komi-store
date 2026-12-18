package zed.rainxch.core.data.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.repository.MirrorRepository
import zed.rainxch.core.domain.repository.ProxyRepository
import kotlin.concurrent.Volatile

@Suppress("TooManyFunctions")
object ProxyManager {
    const val REASON_MIRROR_CHANGED = "mirrorChanged"

    private val flows: Map<ProxyScope, MutableStateFlow<ProxyConfig>> =
        ProxyScope.entries.associateWith { MutableStateFlow<ProxyConfig>(ProxyConfig.System) }

    private val _mirrorFlow = MutableStateFlow<MirrorActive?>(null)
    val mirrorFlow: StateFlow<MirrorActive?> = _mirrorFlow.asStateFlow()
    private val networkChangeSignalState = MutableStateFlow(0L)
    internal val networkChangeSignal: StateFlow<Long> = networkChangeSignalState.asStateFlow()

    @Volatile
    private var networkChangeReason: String = "proxyOrMirrorChanged"
    internal val lastNetworkChangeReason: String get() = networkChangeReason
    private var mirrorCollectorJob: Job? = null

    private val seedMutex = Mutex()

    @Volatile private var seedJob: Job? = null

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
                        if (changed) bumpNetworkChangeSignal("proxyBootstrap")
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
        bumpNetworkChangeSignal()
    }

    fun currentMirror(): MirrorActive? = _mirrorFlow.value

    fun currentMirrorTemplate(): String? = _mirrorFlow.value?.template

    internal fun setMirror(active: MirrorActive?) {
        if (_mirrorFlow.value == active) return
        _mirrorFlow.value = active
        bumpNetworkChangeSignal()
    }

    private fun bumpNetworkChangeSignal(reason: String = "proxyOrMirrorChanged") {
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
        mirrorCollectorJob =
            scope.launch {
                combine(
                    repository.observePreference(),
                    repository.observeCatalog(),
                ) { pref, catalog ->
                    when (pref) {
                        MirrorPreference.Direct -> {
                            null
                        }

                        is MirrorPreference.Custom -> {
                            MirrorActive(
                                template = pref.template,
                                trafficKinds = setOf(TrafficKind.RELEASE_ASSET, TrafficKind.RAW_FILE),
                            )
                        }

                        is MirrorPreference.Selected -> {
                            val cfg = catalog.firstOrNull { it.id == pref.id }
                            val template = cfg?.urlTemplate
                            if (cfg == null || template == null) {
                                null
                            } else {
                                MirrorActive(template = template, trafficKinds = cfg.trafficKinds)
                            }
                        }
                    }
                }.collect { active ->
                    setMirror(active)
                }
            }
    }

    fun bootstrapMirror(
        repository: MirrorRepository,
        scope: CoroutineScope,
    ) {
        startMirrorCollector(repository, scope)
    }
}
