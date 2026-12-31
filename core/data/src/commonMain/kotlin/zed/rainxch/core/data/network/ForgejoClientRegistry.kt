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
            .onEach { config ->
                val previous =
                    mutex.withLock {
                        if (closed || config == appliedConfig) {
                            emptyList()
                        } else {
                            appliedConfig = config
                            val replacements =
                                clients.keys.associateWith { host ->
                                    buildClient(host, config)
                                }
                            val old = clients.values.toList()
                            clients.clear()
                            clients.putAll(replacements)
                            old
                        }
                    }
                previous.forEach { client ->
                    val _ = runCatching { client.close() }
                }
            }.launchIn(scope)
    }

    suspend fun clientFor(host: String): ForgejoApiClient {
        val key = host.lowercase().trim()
        return mutex.withLock {
            check(!closed) { "ForgejoClientRegistry is already closed" }
            clients.getOrPut(key) {
                buildClient(key, appliedConfig)
            }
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
        toClose.forEach { client ->
            val _ = runCatching { client.close() }
        }
        scope.cancel()
    }
}
