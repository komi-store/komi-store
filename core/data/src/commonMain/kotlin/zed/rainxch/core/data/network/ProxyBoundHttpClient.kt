package zed.rainxch.core.data.network

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import zed.rainxch.core.domain.model.settings.ProxyConfig

// Tracks a proxy StateFlow and hot-swaps an HttpClient whenever the active proxy changes.
// Synchronized state covers (appliedConfig, current, closed) so buildClient runs outside the lock,
// close() never leaks an in-flight build, and retire() runs asynchronously without blocking swaps.
@Suppress("LongParameterList")
class ProxyBoundHttpClient private constructor(
    private val proxyConfigFlow: StateFlow<ProxyConfig?>?,
    externalScope: CoroutineScope?,
    private val lazy: Boolean,
    private val retire: suspend (HttpClient) -> Unit,
    private val buildPendingClient: (() -> HttpClient)?,
    private val buildClient: ((ProxyConfig) -> HttpClient)?,
    fixedClient: HttpClient?,
) {
    constructor(
        proxyConfigFlow: StateFlow<ProxyConfig?>,
        externalScope: CoroutineScope? = null,
        lazy: Boolean = false,
        retire: suspend (HttpClient) -> Unit = { client -> client.close() },
        buildPendingClient: (() -> HttpClient)? = null,
        buildClient: (ProxyConfig) -> HttpClient,
    ) : this(
        proxyConfigFlow = proxyConfigFlow,
        externalScope = externalScope,
        lazy = lazy,
        retire = retire,
        buildPendingClient = buildPendingClient,
        buildClient = buildClient,
        fixedClient = null,
    )

    private val lock = Any()
    private val rebuildLock = Any()
    private val ownsScope = externalScope == null && proxyConfigFlow != null
    private val scope: CoroutineScope? =
        if (proxyConfigFlow != null) {
            externalScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
        } else {
            null
        }

    private var appliedConfigInitialized: Boolean = false
    private var appliedConfig: ProxyConfig? = null
    private var current: HttpClient? = fixedClient
    private var closed: Boolean = false
    private val collectorJob: Job?

    init {
        if (proxyConfigFlow != null && buildClient != null && scope != null) {
            if (!lazy) {
                val initialConfig = proxyConfigFlow.value
                val initialClient = buildForConfig(initialConfig)
                synchronized(lock) {
                    appliedConfigInitialized = true
                    appliedConfig = initialConfig
                    current = initialClient
                }
            }
            collectorJob =
                proxyConfigFlow
                    .onEach { config -> rebuildIfChanged(config) }
                    .launchIn(scope)
        } else {
            collectorJob = null
        }
    }

    val client: HttpClient
        get() {
            val flow = proxyConfigFlow
            val shouldSyncRebuild =
                synchronized(lock) {
                    val existing = current
                    if (existing != null) {
                        if (flow == null || !appliedConfigInitialized || flow.value == appliedConfig) {
                            return existing
                        }
                        true
                    } else {
                        check(!closed) { "ProxyBoundHttpClient is already closed" }
                        false
                    }
                }
            if (shouldSyncRebuild && flow != null) {
                rebuildIfChanged(flow.value)
                synchronized(lock) {
                    current?.let { return it }
                    check(!closed) { "ProxyBoundHttpClient is already closed" }
                }
            }
            return initializeLazily()
        }

    internal fun currentOrNull(): HttpClient? = synchronized(lock) { current }

    private fun initializeLazily(): HttpClient {
        val flow = checkNotNull(proxyConfigFlow) { "ProxyBoundHttpClient has no flow" }
        val targetConfig = flow.value
        val created = buildForConfig(targetConfig)
        var installed = false
        val winner =
            synchronized(lock) {
                when {
                    closed -> {
                        null
                    }

                    current != null -> {
                        current
                    }

                    else -> {
                        current = created
                        appliedConfigInitialized = true
                        appliedConfig = targetConfig
                        installed = true
                        created
                    }
                }
            }
        if (!installed) {
            closeQuietly(created)
        }
        return winner ?: error("ProxyBoundHttpClient is already closed")
    }

    private fun buildForConfig(config: ProxyConfig?): HttpClient {
        val builder = checkNotNull(buildClient) { "ProxyBoundHttpClient has no builder" }
        return if (config != null) {
            builder(config)
        } else {
            buildPendingClient?.invoke() ?: builder(ProxyConfig.System)
        }
    }

    private fun rebuildIfChanged(config: ProxyConfig?) {
        if (buildClient == null) return
        synchronized(rebuildLock) {
            val shouldBuild =
                synchronized(lock) {
                    !closed &&
                        (!lazy || current != null) &&
                        (!appliedConfigInitialized || config != appliedConfig)
                }
            if (shouldBuild) {
                tryBuildReplacement(config)?.let { replacement ->
                    installReplacement(config, replacement)
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun tryBuildReplacement(config: ProxyConfig?): HttpClient? =
        try {
            buildForConfig(config)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Logger.w(t) { "ProxyBoundHttpClient failed to build replacement client for $config; keeping current" }
            null
        }

    private fun installReplacement(
        config: ProxyConfig?,
        replacement: HttpClient,
    ) {
        var discardReplacement = false
        var previous: HttpClient? = null
        synchronized(lock) {
            if (closed || (appliedConfigInitialized && config == appliedConfig)) {
                discardReplacement = true
            } else {
                previous = current
                current = replacement
                appliedConfigInitialized = true
                appliedConfig = config
            }
        }
        if (discardReplacement) {
            closeQuietly(replacement)
        } else {
            previous?.let(::launchRetire)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun launchRetire(oldClient: HttpClient) {
        val targetScope = scope
        if (targetScope == null) {
            closeQuietly(oldClient)
            return
        }
        targetScope.launch {
            try {
                retire(oldClient)
            } catch (ce: CancellationException) {
                closeQuietly(oldClient)
                throw ce
            } catch (t: Throwable) {
                Logger.w(t) { "ProxyBoundHttpClient retire failed; forcing close" }
                closeQuietly(oldClient)
            }
        }
    }

    fun close() {
        collectorJob?.cancel()
        val toClose =
            synchronized(lock) {
                if (closed) return
                closed = true
                val existing = current
                current = null
                existing
            }
        toClose?.let(::closeQuietly)
        if (ownsScope) {
            scope?.cancel()
        }
    }

    private fun closeQuietly(httpClient: HttpClient) {
        val _ = runCatching { httpClient.close() }
    }

    companion object {
        fun fixed(client: HttpClient): ProxyBoundHttpClient =
            ProxyBoundHttpClient(
                proxyConfigFlow = null,
                externalScope = null,
                lazy = false,
                retire = { it.close() },
                buildPendingClient = null,
                buildClient = null,
                fixedClient = client,
            )
    }
}
