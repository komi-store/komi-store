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
class ProxyBoundHttpClient private constructor(
    private val proxyConfigFlow: StateFlow<ProxyConfig>?,
    externalScope: CoroutineScope?,
    private val lazy: Boolean,
    private val retire: suspend (HttpClient) -> Unit,
    private val buildClient: ((ProxyConfig) -> HttpClient)?,
    fixedClient: HttpClient?,
) {
    constructor(
        proxyConfigFlow: StateFlow<ProxyConfig>,
        externalScope: CoroutineScope? = null,
        lazy: Boolean = false,
        retire: suspend (HttpClient) -> Unit = { client -> client.close() },
        buildClient: (ProxyConfig) -> HttpClient,
    ) : this(
        proxyConfigFlow = proxyConfigFlow,
        externalScope = externalScope,
        lazy = lazy,
        retire = retire,
        buildClient = buildClient,
        fixedClient = null,
    )

    private val lock = Any()
    private val ownsScope = externalScope == null && proxyConfigFlow != null
    private val scope: CoroutineScope? =
        if (proxyConfigFlow != null) {
            externalScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
        } else {
            null
        }

    private var appliedConfig: ProxyConfig? = null
    private var current: HttpClient? = fixedClient
    private var closed: Boolean = false
    private val collectorJob: Job?

    init {
        if (proxyConfigFlow != null && buildClient != null && scope != null) {
            if (!lazy) {
                val initialConfig = proxyConfigFlow.value
                val initialClient = buildClient.invoke(initialConfig)
                synchronized(lock) {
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
            synchronized(lock) {
                current?.let { return it }
                check(!closed) { "ProxyBoundHttpClient is already closed" }
            }
            return initializeLazily()
        }

    internal fun currentOrNull(): HttpClient? = synchronized(lock) { current }

    private fun initializeLazily(): HttpClient {
        val flow = checkNotNull(proxyConfigFlow) { "ProxyBoundHttpClient has no flow" }
        val builder = checkNotNull(buildClient) { "ProxyBoundHttpClient has no builder" }
        val targetConfig = flow.value
        val created = builder(targetConfig)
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

    private fun rebuildIfChanged(config: ProxyConfig) {
        val builder = buildClient ?: return
        val shouldBuild =
            synchronized(lock) {
                !closed && (!lazy || current != null) && config != appliedConfig
            }
        if (shouldBuild) {
            tryBuildReplacement(builder, config)?.let { replacement ->
                installReplacement(config, replacement)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun tryBuildReplacement(
        builder: (ProxyConfig) -> HttpClient,
        config: ProxyConfig,
    ): HttpClient? =
        try {
            builder(config)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Logger.w(t) { "ProxyBoundHttpClient failed to build replacement client for $config; keeping current" }
            null
        }

    private fun installReplacement(
        config: ProxyConfig,
        replacement: HttpClient,
    ) {
        var discardReplacement = false
        var previous: HttpClient? = null
        synchronized(lock) {
            if (closed || config == appliedConfig) {
                discardReplacement = true
            } else {
                previous = current
                current = replacement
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
                buildClient = null,
                fixedClient = client,
            )
    }
}
