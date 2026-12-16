package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.plugin
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.isSuccess
import io.ktor.http.takeFrom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.scheduling.scheduleLeaseZombieMonitor
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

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
        InitArgs(
            initialConfig = proxyConfigFlow.value,
            proxyConfigFlow = proxyConfigFlow,
            gateway = gateway,
            scope = appScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default),
            ownsScope = appScope == null,
            settlementScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        ),
    )

    private constructor(args: InitArgs) : this(
        initialClient = buildClient(args.initialConfig, args.gateway, args.settlementScope),
        ownsScope = args.ownsScope,
        scope = args.scope,
    ) {
        val builder: (ProxyConfig) -> HttpClient = { cfg -> buildClient(cfg, args.gateway, args.settlementScope) }
        args.proxyConfigFlow
            .filter { config -> config != args.initialConfig }
            .distinctUntilChanged()
            .onEach { config -> rebuildWith(config, builder) }
            .launchIn(scope)
    }

    private data class InitArgs(
        val initialConfig: ProxyConfig,
        val proxyConfigFlow: StateFlow<ProxyConfig>,
        val gateway: NetworkGateway,
        val scope: CoroutineScope,
        val ownsScope: Boolean,
        val settlementScope: CoroutineScope,
    )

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
        private const val CONNECT_TIMEOUT_MS = 5_000L
        private const val SOCKET_TIMEOUT_MS = 15_000L
        private const val DEFAULT_MEDIA_HOST = "media"
        private const val OWNER = "CoilMedia"
        private const val AVATAR_HOST = "avatars.githubusercontent.com"
        private const val AVATAR_SIZE = 160
        private const val MAX_FAILED_URLS = 256
        private val NEGATIVE_CACHE_TTL = 60.seconds
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        internal fun createForTesting(
            baseClient: HttpClient,
            gateway: NetworkGateway,
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        ): CoilHttpClientProvider {
            val configured = baseClient.config { expectSuccess = false }
            val settlementScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            installMediaGatewayInterceptor(configured, gateway, settlementScope)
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

        @Suppress("LongMethod", "ThrowsCount", "TooGenericExceptionCaught")
        internal fun installMediaGatewayInterceptor(
            client: HttpClient,
            gateway: NetworkGateway,
            releaseScope: CoroutineScope,
        ) {
            val failedUrls = mutableMapOf<String, TimeMark>()
            val failedUrlsMutex = Mutex()
            client.plugin(HttpSend).intercept { request ->
                avatarSizedUrl(request.url.build())?.let { adjusted -> request.url.takeFrom(adjusted) }
                val requestKey = request.url.build().toString()
                val failedRecently =
                    failedUrlsMutex.withLock {
                        val mark = failedUrls[requestKey]
                        when {
                            mark == null -> {
                                false
                            }

                            mark.elapsedNow() < NEGATIVE_CACHE_TTL -> {
                                true
                            }

                            else -> {
                                failedUrls.remove(requestKey)
                                false
                            }
                        }
                    }
                if (failedRecently) {
                    throw IOException("Media request failed within the last ${NEGATIVE_CACHE_TTL.inWholeSeconds}s: $requestKey")
                }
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
                val grant = acquireMediaLease(gateway, egress, context)
                val binding =
                    MediaAttemptBinding(
                        settled = AtomicBoolean(false),
                        gateway = gateway,
                        lease = grant.lease,
                        leaseHolderJob = grant.leaseHolderJob,
                        egress = egress,
                        context = context,
                    )
                val requestFinished = AtomicBoolean(false)
                val requestJob = request.executionContext
                val call: HttpClientCall =
                    try {
                        coroutineScope {
                            val watcher =
                                launch(start = CoroutineStart.UNDISPATCHED) {
                                    try {
                                        awaitCancellation()
                                    } finally {
                                        if (!requestFinished.get()) {
                                            requestJob.cancel()
                                            gateway.scheduleLeaseZombieMonitor(grant.lease)
                                        }
                                    }
                                }
                            try {
                                execute(request).also { requestFinished.set(true) }
                            } finally {
                                watcher.cancel()
                            }
                        }
                    } catch (e: CancellationException) {
                        settleImmediately(
                            binding = binding,
                            signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                        )
                        throw e
                    } catch (e: Exception) {
                        failedUrlsMutex.withLock {
                            recordFailedUrlLocked(failedUrls, requestKey)
                        }
                        settleImmediately(
                            binding = binding,
                            signal = GatewayNetworkRunner.classifyThrowableSignal(e),
                        )
                        throw e
                    }
                val finalResponse = call.response.status.value !in REDIRECT_STATUS_CODES
                if (finalResponse) {
                    if (call.response.status.isSuccess()) {
                        failedUrlsMutex.withLock { failedUrls.remove(requestKey) }
                    } else {
                        failedUrlsMutex.withLock {
                            recordFailedUrlLocked(failedUrls, requestKey)
                        }
                    }
                    attachStreamCompletionSettlement(call, binding, releaseScope)
                } else {
                    // Release the intermediate redirect lease immediately so the next hop can
                    // acquire media capacity; intermediate responses neither settle a signal nor
                    // enter the negative cache.
                    settleImmediately(binding = binding, signal = null)
                }
                call
            }
        }

        private fun recordFailedUrlLocked(
            failedUrls: MutableMap<String, TimeMark>,
            requestKey: String,
        ) {
            failedUrls.remove(requestKey)
            if (failedUrls.size >= MAX_FAILED_URLS) {
                failedUrls.remove(failedUrls.keys.first())
            }
            failedUrls[requestKey] = TimeSource.Monotonic.markNow()
        }

        private fun avatarSizedUrl(url: Url): Url? {
            if (!url.host.equals(AVATAR_HOST, ignoreCase = true)) return null
            val parameters = url.parameters
            return if (parameters["s"] != null || parameters["size"] != null) {
                null
            } else {
                URLBuilder(url).apply { this.parameters.append("s", AVATAR_SIZE.toString()) }.build()
            }
        }

        private data class MediaAttemptBinding(
            val settled: AtomicBoolean,
            val gateway: NetworkGateway,
            val lease: NetworkGateway.Lease,
            val leaseHolderJob: Job,
            val egress: NetworkEgress,
            val context: NetworkAttemptContext,
        )

        private data class MediaLeaseGrant(
            val lease: NetworkGateway.Lease,
            val leaseHolderJob: Job,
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
                    if (!binding.settled.compareAndSet(false, true)) return@invokeOnCompletion
                    if (cause is CancellationException) {
                        runCatching { call.cancel() }
                        binding.gateway.scheduleLeaseZombieMonitor(binding.lease)
                    }
                    // NonCancellable keeps the release/report settlement alive even when the
                    // provider/app scope that owns releaseScope has already been cancelled.
                    // Settlement runs on a dedicated provider scope so cancelling the app/request
                    // scope can never drop a granted lease on the floor.
                    releaseScope.launch {
                        try {
                            binding.gateway.release(binding.lease)
                            binding.gateway.reportSignal(
                                egress = binding.egress,
                                signal = finalSignal,
                                context = binding.context,
                            )
                        } finally {
                            binding.leaseHolderJob.cancel()
                        }
                    }
                }
            } else {
                settleImmediately(binding = binding, signal = responseSignal)
            }
        }

        private suspend fun settleImmediately(
            binding: MediaAttemptBinding,
            signal: AdapterSignal?,
        ) {
            if (!binding.settled.compareAndSet(false, true)) return
            withContext(NonCancellable) {
                try {
                    binding.gateway.release(binding.lease)
                    if (signal != null) {
                        binding.gateway.reportSignal(
                            egress = binding.egress,
                            signal = signal,
                            context = binding.context,
                        )
                    }
                } finally {
                    binding.leaseHolderJob.cancel()
                }
            }
        }

        private suspend fun acquireMediaLease(
            gateway: NetworkGateway,
            egress: NetworkEgress,
            context: NetworkAttemptContext,
        ): MediaLeaseGrant {
            val leaseHolderJob = Job()
            return when (val outcome = gateway.awaitGrant(egress, context, leaseHolderJob = leaseHolderJob)) {
                is NetworkGateway.LeaseOutcome.Executed -> {
                    MediaLeaseGrant(lease = outcome.value, leaseHolderJob = leaseHolderJob)
                }

                is NetworkGateway.LeaseOutcome.Refused -> {
                    leaseHolderJob.cancel()
                    throw IOException("Media gateway refused: ${outcome.admission}")
                }
            }
        }
    }
}
