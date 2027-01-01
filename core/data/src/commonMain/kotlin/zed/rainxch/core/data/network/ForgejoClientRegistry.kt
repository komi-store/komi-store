package zed.rainxch.core.data.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.HostTokenRepository

class ForgejoClientRegistry(
    private val proxyConfigFlow: StateFlow<ProxyConfig?>,
    private val hostTokenRepository: HostTokenRepository,
    private val clientFactory: ((String, ProxyConfig) -> ForgejoApiClient)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private var appliedConfig: ProxyConfig? = proxyConfigFlow.value
    private var closed: Boolean = false
    private val clients = mutableMapOf<String, ForgejoApiClient>()

    init {
        proxyConfigFlow
            .onEach {
                val previous =
                    mutex.withLock {
                        if (closed) emptyList() else applyCurrentConfigLocked()
                    }
                closeAll(previous)
            }.launchIn(scope)
    }

    suspend fun clientFor(host: String): ForgejoApiClient {
        val key = host.lowercase().trim()
        val previous: List<ForgejoApiClient>
        val client =
            mutex.withLock {
                check(!closed) { "ForgejoClientRegistry is already closed" }
                // The collector above may not have run yet for a proxy that was just changed.
                previous = applyCurrentConfigLocked()
                clients.getOrPut(key) {
                    buildClient(key, appliedConfig)
                }
            }
        closeAll(previous)
        return client
    }

    private fun applyCurrentConfigLocked(): List<ForgejoApiClient> {
        val config = proxyConfigFlow.value
        if (config == appliedConfig) return emptyList()
        appliedConfig = config
        val replacements =
            clients.keys.associateWith { host ->
                buildClient(host, config)
            }
        val old = clients.values.toList()
        clients.clear()
        clients.putAll(replacements)
        return old
    }

    private fun closeAll(toClose: List<ForgejoApiClient>) {
        toClose.forEach { client ->
            val _ = runCatching { client.close() }
        }
    }

    private fun buildClient(
        host: String,
        config: ProxyConfig?,
    ): ForgejoApiClient =
        when {
            config != null && clientFactory != null -> {
                clientFactory.invoke(host, config)
            }

            config != null -> {
                ForgejoApiClient(
                    host = host,
                    proxyConfig = config,
                    hostTokenRepository = hostTokenRepository,
                )
            }

            else -> {
                ForgejoApiClient(
                    host = host,
                    proxyConfigFlow = proxyConfigFlow,
                    hostTokenRepository = hostTokenRepository,
                )
            }
        }

    suspend fun close() {
        val toClose =
            mutex.withLock {
                if (closed) return@withLock emptyList()
                closed = true
                val existing = clients.values.toList()
                clients.clear()
                existing
            }
        closeAll(toClose)
        scope.cancel()
    }
}
