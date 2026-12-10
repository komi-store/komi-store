package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.plugin
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.Volatile

// Discovery-proxy-aware HTTP client provider for Coil that routes every media request through
// NetworkGateway's MediaProbe pool and releases its lease immediately on stream close or cancellation.
class CoilHttpClientProvider private constructor(
    initialClient: HttpClient,
    private val ownsScope: Boolean,
    private val scope: CoroutineScope,
) {
    constructor(
        proxyConfigFlow: StateFlow<ProxyConfig>,
        gateway: NetworkGateway,
        appScope: CoroutineScope? = null,
    ) : this(
        initialClient =
            buildClient(
                config = proxyConfigFlow.value,
                gateway = gateway,
                releaseScope = appScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default),
            ),
        ownsScope = appScope == null,
        scope = appScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default),
    ) {
        val builder: (ProxyConfig) -> HttpClient = { cfg -> buildClient(cfg, gateway, scope) }
        proxyConfigFlow
            .drop(1)
            .distinctUntilChanged()
            .onEach { config -> rebuildWith(config, builder) }
            .launchIn(scope)
    }

    private val rebuildMutex = Mutex()

    @Volatile
    private var currentClient: HttpClient = initialClient

    val client: HttpClient get() = currentClient

    private suspend fun rebuildWith(
        config: ProxyConfig,
        builder: (ProxyConfig) -> HttpClient,
    ) {
        rebuildMutex.withLock {
            val replacement = builder(config)
            val previous = currentClient
            currentClient = replacement
            previous.close()
        }
    }

    fun close() {
        currentClient.close()
        if (ownsScope) {
            scope.cancel()
        }
    }

    companion object {
        private const val REQUEST_TIMEOUT_MS = 15_000L
        private const val CONNECT_TIMEOUT_MS = 8_000L
        private const val SOCKET_TIMEOUT_MS = 15_000L
        private const val MAX_ADMIT_RETRIES = 6
        private const val MAX_DEFER_WAIT_MS = 10_000L
        private const val WAIT_SIGNAL_TIMEOUT_MS = 3_000L
        private const val DEFAULT_MEDIA_HOST = "media"
        private const val OWNER = "CoilMedia"

        internal fun createForTesting(
            baseClient: HttpClient,
            gateway: NetworkGateway,
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        ): CoilHttpClientProvider {
            val configured = baseClient.config { expectSuccess = false }
            installMediaGatewayInterceptor(configured, gateway, scope)
            return CoilHttpClientProvider(
                initialClient = configured,
                ownsScope = false,
                scope = scope,
            )
        }

        private fun buildClient(
            config: ProxyConfig,
            gateway: NetworkGateway,
            releaseScope: CoroutineScope,
        ): HttpClient =
            createPlatformHttpClient(config)
                .config {
                    install(HttpTimeout) {
                        requestTimeoutMillis = REQUEST_TIMEOUT_MS
                        connectTimeoutMillis = CONNECT_TIMEOUT_MS
                        socketTimeoutMillis = SOCKET_TIMEOUT_MS
                    }
                    defaultRequest {
                        header(HttpHeaders.UserAgent, "GithubStore/1.0 (KMP)")
                    }
                    expectSuccess = false
                }.also { created ->
                    installMediaGatewayInterceptor(created, gateway, releaseScope)
                }

        @Suppress("TooGenericExceptionCaught")
        internal fun installMediaGatewayInterceptor(
            client: HttpClient,
            gateway: NetworkGateway,
            releaseScope: CoroutineScope,
        ) {
            client.plugin(HttpSend).intercept { request ->
                val host =
                    request.url.host
                        .lowercase()
                        .ifBlank { DEFAULT_MEDIA_HOST }
                val egress =
                    NetworkEgress(
                        host = host,
                        credentialGroup = "media:$host",
                        source = NetworkSource.Browse,
                        trafficClass = NetworkTrafficClass.MediaProbe,
                        sourceKey = "media:$host",
                    )
                val requestPath = request.url.pathSegments.joinToString("/")
                val context =
                    NetworkAttemptContext(
                        operationId = "coil:$host:/$requestPath",
                        owner = OWNER,
                        demand = TaskDemand.ForegroundNeeded,
                        userInitiated = false,
                    )
                val lease = acquireMediaLease(gateway, egress, context)
                val binding =
                    MediaAttemptBinding(
                        settled = AtomicBoolean(false),
                        gateway = gateway,
                        lease = lease,
                        egress = egress,
                        context = context,
                    )
                val call: HttpClientCall =
                    try {
                        execute(request)
                    } catch (e: CancellationException) {
                        settleImmediately(
                            binding = binding,
                            signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                        )
                        throw e
                    } catch (e: Exception) {
                        settleImmediately(
                            binding = binding,
                            signal = GatewayNetworkRunner.classifyThrowableSignal(e),
                        )
                        throw e
                    }
                attachStreamCompletionSettlement(call, binding, releaseScope)
                call
            }
        }

        private data class MediaAttemptBinding(
            val settled: AtomicBoolean,
            val gateway: NetworkGateway,
            val lease: NetworkGateway.Lease,
            val egress: NetworkEgress,
            val context: NetworkAttemptContext,
        )

        private suspend fun attachStreamCompletionSettlement(
            call: HttpClientCall,
            binding: MediaAttemptBinding,
            releaseScope: CoroutineScope,
        ) {
            val responseSignal = GatewayNetworkRunner.classifyHttpResponseSignal(call.response)
            val responseJob = call.response.coroutineContext[Job]
            if (responseJob != null && !responseJob.isCompleted) {
                responseJob.invokeOnCompletion { cause ->
                    val finalSignal =
                        when (cause) {
                            null -> responseSignal
                            is CancellationException -> AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled)
                            else -> GatewayNetworkRunner.classifyThrowableSignal(cause)
                        }
                    if (binding.settled.compareAndSet(false, true)) {
                        releaseScope.launch {
                            withContext(NonCancellable) {
                                binding.gateway.release(binding.lease)
                                binding.gateway.reportSignal(
                                    egress = binding.egress,
                                    signal = finalSignal,
                                    context = binding.context,
                                )
                            }
                        }
                    }
                }
            } else {
                settleImmediately(binding = binding, signal = responseSignal)
            }
        }

        private suspend fun settleImmediately(
            binding: MediaAttemptBinding,
            signal: AdapterSignal,
        ) {
            if (!binding.settled.compareAndSet(false, true)) return
            withContext(NonCancellable) {
                binding.gateway.release(binding.lease)
                binding.gateway.reportSignal(
                    egress = binding.egress,
                    signal = signal,
                    context = binding.context,
                )
            }
        }

        @Suppress("ReturnCount")
        private suspend fun acquireMediaLease(
            gateway: NetworkGateway,
            egress: NetworkEgress,
            context: NetworkAttemptContext,
        ): NetworkGateway.Lease {
            var attempt = 0
            var failureMessage: String? = null
            while (attempt < MAX_ADMIT_RETRIES && failureMessage == null) {
                attempt += 1
                currentCoroutineContext().ensureActive()
                when (val admission = gateway.admit(egress, context)) {
                    is NetworkGateway.Admission.Grant -> {
                        return admission.lease
                    }

                    is NetworkGateway.Admission.DeferUntil -> {
                        val waitMs = (admission.monotonicAtMs - gateway.currentMonotonicMs()).coerceIn(1L, MAX_DEFER_WAIT_MS)
                        delay(waitMs)
                    }

                    is NetworkGateway.Admission.WaitSignal -> {
                        withTimeoutOrNull(WAIT_SIGNAL_TIMEOUT_MS) {
                            gateway.availabilitySignals.first()
                        }
                    }

                    is NetworkGateway.Admission.FailFast -> {
                        failureMessage = "Media gateway refused (${admission.code.wireName}): ${admission.reason}"
                    }

                    is NetworkGateway.Admission.SwitchHop -> {
                        failureMessage = "Media gateway switch hop (${admission.code.wireName}): ${admission.reason}"
                    }
                }
            }
            throw IOException(failureMessage ?: "Media gateway budget exhausted after $attempt attempts")
        }
    }
}
