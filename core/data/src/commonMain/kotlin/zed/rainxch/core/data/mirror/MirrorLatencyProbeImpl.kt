package zed.rainxch.core.data.mirror

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import zed.rainxch.core.data.network.DiscoveryClientProvider
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.GatewayHttpExecutor
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.network.MirrorLatencyProbe
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.TaskDemand
import kotlin.time.TimeSource

class MirrorLatencyProbeImpl(
    private val clientProvider: () -> HttpClient,
    private val gateway: NetworkGateway? = null,
) : MirrorLatencyProbe {
    constructor(
        clientProvider: DiscoveryClientProvider,
        gateway: NetworkGateway? = null,
    ) : this(
        clientProvider = { clientProvider.client },
        gateway = gateway,
    )

    constructor(
        client: HttpClient,
        gateway: NetworkGateway? = null,
    ) : this(
        clientProvider = { client },
        gateway = gateway,
    )

    private val gatewayExecutor: GatewayHttpExecutor? = gateway?.let { GatewayHttpExecutor(it) }

    override suspend fun probe(mirrors: List<MirrorConfig>): Map<String, Int> = probe(mirrors, userInitiated = true)

    override suspend fun probe(
        mirrors: List<MirrorConfig>,
        userInitiated: Boolean,
    ): Map<String, Int> {
        val targets = probeTargets(mirrors)
        if (targets.isEmpty()) return emptyMap()

        val gate = Semaphore(MAX_PARALLEL_PROBES)
        return coroutineScope {
            targets
                .map { (id, url) ->
                    async {
                        gate.withPermit { id to bestOfTwo(url, userInitiated) }
                    }
                }.awaitAll()
                .mapNotNull { (id, latencyMs) -> latencyMs?.let { id to it } }
                .toMap()
        }
    }

    @Suppress("ReturnCount")
    private suspend fun bestOfTwo(
        url: String,
        userInitiated: Boolean,
    ): Int? {
        val cold = measure(url, COLD_TIMEOUT_MS, userInitiated) ?: return null
        val warm = measure(url, WARM_TIMEOUT_MS, userInitiated) ?: return cold
        return minOf(cold, warm)
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun measure(
        url: String,
        timeoutMs: Long,
        userInitiated: Boolean,
    ): Int? {
        val executor = gatewayExecutor
        if (executor == null) {
            return runDirectProbe(url, timeoutMs)
        }
        val host = GatewayNetworkRunner.extractHost(url, UNKNOWN_HOST)
        val egress =
            NetworkEgress(
                host = host,
                credentialGroup = "mirror-probe:$host",
                trafficClass = NetworkTrafficClass.MediaProbe,
                source = NetworkSource.Browse,
                sourceKey = "mirror:$host",
            )
        val residency = currentCoroutineContext()[RequestResidencyElement]?.residency ?: RequestResidency.BackgroundResident
        val context =
            NetworkAttemptContext(
                operationId = "mirror-probe:$host",
                owner = "MirrorLatencyProbe",
                demand = TaskDemand.ForegroundNeeded,
                userInitiated = userInitiated,
                residency = residency,
            )
        val exec =
            executor.execute(
                egress = egress,
                context = context,
                classifyResult = { attempt -> attempt.signal },
            ) {
                executeProbeRequest(url, timeoutMs)
            }
        return when (exec) {
            is GatewayHttpExecutor.Execution.Completed -> exec.value.latencyMs
            else -> null
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runDirectProbe(
        url: String,
        timeoutMs: Long,
    ): Int? =
        try {
            executeProbeRequest(url, timeoutMs).latencyMs
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private suspend fun executeProbeRequest(
        url: String,
        timeoutMs: Long,
    ): ProbeAttempt {
        val mark = TimeSource.Monotonic.markNow()
        val response =
            clientProvider().get(url) {
                timeout {
                    requestTimeoutMillis = timeoutMs
                    connectTimeoutMillis = timeoutMs
                    socketTimeoutMillis = timeoutMs
                }
            }
        response.bodyAsText()
        val elapsedMs = mark.elapsedNow().inWholeMilliseconds
        if (response.status.isSuccess()) {
            return ProbeAttempt(latencyMs = elapsedMs.toInt(), signal = AdapterSignal.Ok)
        }
        val httpSignal = GatewayNetworkRunner.classifyHttpResponseSignal(response)
        val probeSignal =
            if (httpSignal is AdapterSignal.RateLimited) {
                httpSignal
            } else {
                AdapterSignal.HardFail(
                    reason = "probeHttp${response.status.value}",
                    isConnectivityError = false,
                )
            }
        return ProbeAttempt(latencyMs = null, signal = probeSignal)
    }

    private data class ProbeAttempt(
        val latencyMs: Int?,
        val signal: AdapterSignal,
    )

    private companion object {
        const val MAX_PARALLEL_PROBES = 6
        const val COLD_TIMEOUT_MS = 12_000L
        const val WARM_TIMEOUT_MS = 5_000L
        const val UNKNOWN_HOST = "unknown"
    }
}

internal fun probeTargets(mirrors: List<MirrorConfig>): List<Pair<String, String>> =
    mirrors.mapNotNull { mirror ->
        MirrorRewriter.mirrorProbeUrl(mirror.urlTemplate)?.let { mirror.id to it }
    }
