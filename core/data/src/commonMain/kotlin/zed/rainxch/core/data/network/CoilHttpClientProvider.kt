package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.call.HttpClientCall
import io.ktor.client.call.replaceResponse
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.plugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.takeFrom
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.close
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.scheduling.scheduleLeaseZombieMonitor
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.network.ALLOW_OVERSIZE_IMAGE_HEADER
import zed.rainxch.core.domain.network.APPROVED_MAX_MEDIA_IMAGE_BYTES
import zed.rainxch.core.domain.network.DEFAULT_MAX_MEDIA_IMAGE_BYTES
import zed.rainxch.core.domain.scheduling.BACKGROUND_RESIDENT_HEADER_VALUE
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.SCENE_TICKET_HEADER
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

typealias MediaPayloadTooLargeException = zed.rainxch.core.domain.network.MediaPayloadTooLargeException

// Discovery-proxy-aware HTTP client provider for Coil that routes every media request through
// NetworkGateway's MediaProbe pool and releases its lease immediately on stream close or cancellation.
class CoilHttpClientProvider private constructor(
    private val boundClient: ProxyBoundHttpClient,
) {
    constructor(
        proxyConfigFlow: StateFlow<ProxyConfig?>,
        gateway: NetworkGateway,
        appScope: CoroutineScope? = null,
    ) : this(
        boundClient =
            run {
                val settlementScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                ProxyBoundHttpClient(
                    proxyConfigFlow = proxyConfigFlow,
                    externalScope = appScope,
                    buildPendingClient = {
                        configureMediaClient(
                            createPlatformHttpClient(proxyConfigFlow),
                            gateway,
                            settlementScope,
                        )
                    },
                ) { config ->
                    buildClient(config, gateway, settlementScope)
                }
            },
    )

    val client: HttpClient get() = boundClient.client

    fun close() {
        boundClient.close()
    }

    companion object {
        const val SCENE_TICKET_HEADER_NAME = SCENE_TICKET_HEADER
        const val BACKGROUND_RESIDENT_HEADER = BACKGROUND_RESIDENT_HEADER_VALUE
        const val ALLOW_OVERSIZE_HEADER_NAME = ALLOW_OVERSIZE_IMAGE_HEADER
        const val MAX_IMAGE_BYTES = DEFAULT_MAX_MEDIA_IMAGE_BYTES
        const val MAX_APPROVED_IMAGE_BYTES = APPROVED_MAX_MEDIA_IMAGE_BYTES
        private const val MEDIA_OKHTTP_MAX_REQUESTS = 64
        private const val MEDIA_OKHTTP_MAX_REQUESTS_PER_HOST = 32
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val SOCKET_TIMEOUT_MS = 15_000L
        private const val DEFAULT_MEDIA_HOST = "media"
        private const val OWNER = "CoilMedia"
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        fun parseResidencyHeader(value: String?): RequestResidency {
            val trimmed = value?.trim().orEmpty()
            val separator = trimmed.indexOf('|')
            return when {
                trimmed.isEmpty() -> {
                    RequestResidency.Unspecified
                }

                trimmed == BACKGROUND_RESIDENT_HEADER_VALUE -> {
                    RequestResidency.BackgroundResident
                }

                separator <= 0 || separator >= trimmed.lastIndex -> {
                    RequestResidency.Unspecified
                }

                else -> {
                    val slotName = trimmed.substring(0, separator)
                    val contentKey = trimmed.substring(separator + 1)
                    SceneSlot.entries
                        .firstOrNull { it.name == slotName }
                        ?.let { RequestResidency.SceneBound(SceneTicket(slot = it, contentKey = contentKey)) }
                        ?: RequestResidency.Unspecified
                }
            }
        }

        internal fun createForTesting(
            baseClient: HttpClient,
            gateway: NetworkGateway,
            @Suppress("UNUSED_PARAMETER")
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        ): CoilHttpClientProvider {
            val configured = baseClient.config { expectSuccess = false }
            val settlementScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            installMediaGatewayInterceptor(configured, gateway, settlementScope)
            return CoilHttpClientProvider(boundClient = ProxyBoundHttpClient.fixed(configured))
        }

        private fun buildClient(
            config: ProxyConfig,
            gateway: NetworkGateway,
            releaseScope: CoroutineScope,
        ): HttpClient =
            configureMediaClient(
                createPlatformHttpClient(
                    proxyConfig = config,
                    maxRequests = MEDIA_OKHTTP_MAX_REQUESTS,
                    maxRequestsPerHost = MEDIA_OKHTTP_MAX_REQUESTS_PER_HOST,
                ),
                gateway,
                releaseScope,
            )

        private fun configureMediaClient(
            baseClient: HttpClient,
            gateway: NetworkGateway,
            releaseScope: CoroutineScope,
        ): HttpClient =
            baseClient
                .config {
                    install(HttpTimeout) {
                        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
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
            client.plugin(HttpSend).intercept { request ->
                val residency = resolveAndStripResidency(request)
                val maxBytes = resolveAndStripMaxPayloadBytes(request)
                avatarSizedUrl(request.url.build())?.let { adjusted -> request.url.takeFrom(adjusted) }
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
                        residency = residency,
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
                val call = executeWithCancellationWatch(request, binding)
                val finalResponse = call.response.status.value !in REDIRECT_STATUS_CODES
                if (finalResponse) {
                    finalizeMediaCall(call, binding, releaseScope, maxBytes)
                } else {
                    // Release the intermediate redirect lease immediately so the next hop can
                    // acquire media capacity without settling a final signal.
                    settleImmediately(binding = binding, signal = null)
                    call
                }
            }
        }

        private fun resolveAndStripMaxPayloadBytes(request: HttpRequestBuilder): Long {
            val rawHeader = request.headers[ALLOW_OVERSIZE_IMAGE_HEADER]
            if (rawHeader != null) {
                request.headers.remove(ALLOW_OVERSIZE_IMAGE_HEADER)
            }
            val existing = request.attributes.getOrNull(MaxPayloadBytesAttrKey)
            if (existing != null) return existing
            val approved =
                rawHeader != null &&
                    rawHeader.trim().let { value ->
                        value == "1" || value.equals("true", ignoreCase = true)
                    }
            val resolved =
                if (approved) {
                    MAX_APPROVED_IMAGE_BYTES
                } else {
                    MAX_IMAGE_BYTES
                }
            request.attributes.put(MaxPayloadBytesAttrKey, resolved)
            return resolved
        }

        private fun resolveAndStripResidency(request: HttpRequestBuilder): RequestResidency {
            val rawHeader = request.headers[SCENE_TICKET_HEADER]
            if (rawHeader != null) {
                request.headers.remove(SCENE_TICKET_HEADER)
            }
            val existing = request.attributes.getOrNull(ResidencyAttrKey)
            if (existing != null) return existing
            val parsed = parseResidencyHeader(rawHeader)
            if (parsed != RequestResidency.Unspecified) {
                request.attributes.put(ResidencyAttrKey, parsed)
            }
            return parsed
        }
    }
}

private const val MEDIA_COPY_BUFFER_BYTES = 8 * 1024
private const val AVATAR_HOST = "avatars.githubusercontent.com"
private const val AVATAR_SIZE = 320
private val ResidencyAttrKey = AttributeKey<RequestResidency>("KomiRequestResidency")
private val MaxPayloadBytesAttrKey = AttributeKey<Long>("KomiMaxMediaPayloadBytes")

@Suppress("TooGenericExceptionCaught")
private suspend fun io.ktor.client.plugins.Sender.executeWithCancellationWatch(
    request: HttpRequestBuilder,
    binding: MediaAttemptBinding,
): HttpClientCall {
    val requestFinished = AtomicBoolean(false)
    val requestJob = request.executionContext
    return try {
        coroutineScope {
            val watcher =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!requestFinished.get()) {
                            requestJob.cancel()
                            binding.gateway.scheduleLeaseZombieMonitor(binding.lease)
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
        settleImmediately(
            binding = binding,
            signal = GatewayNetworkRunner.classifyThrowableSignal(e),
        )
        throw e
    }
}

private suspend fun finalizeMediaCall(
    call: HttpClientCall,
    binding: MediaAttemptBinding,
    releaseScope: CoroutineScope,
    maxBytes: Long,
): HttpClientCall {
    val contentLength = call.response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (contentLength != null && contentLength > maxBytes) {
        binding.oversizeTripped.set(true)
        cancelQuietly { call.cancel() }
        settleImmediately(binding = binding, signal = AdapterSignal.Ok)
        throw MediaPayloadTooLargeException(contentLength)
    }
    val responseSignal = GatewayNetworkRunner.classifyHttpResponseSignal(call.response)
    val rawChannel = call.response.bodyAsChannel()
    val boundedChannel = ByteChannel(autoFlush = true)
    // The reader gets a failure through the channel. Thrown from a launch it would end the whole app as well.
    val pumpJob =
        releaseScope.async(Dispatchers.IO) {
            copyBoundedMediaChannel(rawChannel, boundedChannel, call, binding, maxBytes)
        }
    attachStreamCompletionSettlement(call, pumpJob, responseSignal, binding, releaseScope)
    return call.replaceResponse { boundedChannel }
}

@Suppress("TooGenericExceptionCaught")
private suspend fun copyBoundedMediaChannel(
    source: ByteReadChannel,
    destination: ByteChannel,
    originCall: HttpClientCall,
    binding: MediaAttemptBinding,
    maxBytes: Long,
) {
    val buffer = ByteArray(MEDIA_COPY_BUFFER_BYTES)
    var totalRead = 0L
    try {
        while (!source.isClosedForRead) {
            val read = source.readAvailable(buffer, 0, buffer.size)
            if (read < 0) break
            totalRead += read.coerceAtLeast(0)
            if (totalRead > maxBytes) {
                val error = MediaPayloadTooLargeException(totalRead)
                binding.oversizeTripped.set(true)
                (destination as ByteWriteChannel).close(error)
                cancelQuietly { source.cancel(error) }
                return
            }
            if (read > 0) destination.writeFully(buffer, 0, read)
        }
        val closedCause = source.closedCause
        if (closedCause != null) {
            (destination as ByteWriteChannel).close(closedCause)
        } else {
            destination.flushAndClose()
        }
    } catch (e: CancellationException) {
        cancelQuietly { source.cancel(e) }
        (destination as ByteWriteChannel).close(e)
        throw e
    } catch (t: Throwable) {
        if (destination.isClosedForWrite && source.closedCause == null) {
            binding.downstreamCancelled.set(true)
            cancelQuietly { source.cancel(t) }
            cancelQuietly { originCall.cancel() }
            return
        }
        cancelQuietly { source.cancel(t) }
        (destination as ByteWriteChannel).close(t)
        throw t
    }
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

@Suppress("TooGenericExceptionCaught")
private inline fun cancelQuietly(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
        return
    }
}

private data class MediaAttemptBinding(
    val settled: AtomicBoolean,
    val gateway: NetworkGateway,
    val lease: NetworkGateway.Lease,
    val leaseHolderJob: Job,
    val egress: NetworkEgress,
    val context: NetworkAttemptContext,
    val oversizeTripped: AtomicBoolean = AtomicBoolean(false),
    val downstreamCancelled: AtomicBoolean = AtomicBoolean(false),
) {
    fun isOversize(cause: Throwable?): Boolean =
        oversizeTripped.get() || generateSequence(cause) { it.cause }.any { it is MediaPayloadTooLargeException }
}

private data class MediaLeaseGrant(
    val lease: NetworkGateway.Lease,
    val leaseHolderJob: Job,
)

private suspend fun attachStreamCompletionSettlement(
    call: HttpClientCall,
    pumpJob: Job,
    responseSignal: AdapterSignal,
    binding: MediaAttemptBinding,
    releaseScope: CoroutineScope,
) {
    val responseJob = call.response.coroutineContext[Job]
    if (responseJob != null && !responseJob.isCompleted) {
        responseJob.invokeOnCompletion { cause ->
            if (cause != null) {
                pumpJob.cancel(cause as? CancellationException ?: CancellationException("Response closed", cause))
            }
            settleStreamOnCompletion(call, cause, responseSignal, binding, releaseScope)
        }
    } else {
        pumpJob.invokeOnCompletion { cause ->
            settleStreamOnCompletion(call, cause, responseSignal, binding, releaseScope)
        }
    }
}

private fun settleStreamOnCompletion(
    call: HttpClientCall,
    cause: Throwable?,
    responseSignal: AdapterSignal,
    binding: MediaAttemptBinding,
    releaseScope: CoroutineScope,
) {
    val isOversize = binding.isOversize(cause)
    val isCancelled = cause is CancellationException || binding.downstreamCancelled.get()
    val finalSignal =
        when {
            isOversize -> AdapterSignal.Ok
            isCancelled -> AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled)
            cause == null -> responseSignal
            else -> GatewayNetworkRunner.classifyThrowableSignal(cause)
        }
    if (!binding.settled.compareAndSet(false, true)) return
    if (isCancelled && !isOversize) {
        cancelQuietly { call.cancel() }
        binding.gateway.scheduleLeaseZombieMonitor(binding.lease)
    }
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

@Suppress("TooGenericExceptionCaught")
private suspend fun acquireMediaLease(
    gateway: NetworkGateway,
    egress: NetworkEgress,
    context: NetworkAttemptContext,
): MediaLeaseGrant {
    val leaseHolderJob = Job()
    val outcome =
        try {
            gateway.awaitGrant(egress, context, leaseHolderJob = leaseHolderJob)
        } catch (t: Throwable) {
            leaseHolderJob.cancel()
            throw t
        }
    return when (outcome) {
        is NetworkGateway.LeaseOutcome.Executed -> {
            MediaLeaseGrant(lease = outcome.value, leaseHolderJob = leaseHolderJob)
        }

        is NetworkGateway.LeaseOutcome.Refused -> {
            leaseHolderJob.cancel()
            throw IOException("Media gateway refused: ${outcome.admission}")
        }
    }
}
