package zed.rainxch.core.data.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import zed.rainxch.core.data.mirror.RoutePlanSnapshot
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.MonotonicClock
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class StallInterruptReason {
    StallTimeout,
    NetworkGenerationReconnect,
    ProxyOrMirrorChanged,
}

// Single byte-stall watchdog covering four tolerance tiers: connecting and waiting for the first byte
// (30s, 10s when another route follows), normal (10s between bytes -> HardFail),
// post-network-change (1.5s -> exempt reconnect up to 2x), and proxy/mirror change (0ms).
class DownloadStallWatchdog(
    private val clock: MonotonicClock,
    private val networkGenerationProvider: () -> Long,
    private val proxyFlow: StateFlow<ProxyConfig?> = ProxyManager.configFlow(ProxyScope.DOWNLOAD),
    private val routePlanFlow: StateFlow<RoutePlanSnapshot> = ProxyManager.routePlanFlow,
    val normalStallTimeoutMs: Long = DEFAULT_NORMAL_STALL_TIMEOUT_MS,
    val networkChangeStallTimeoutMs: Long = DEFAULT_NETWORK_CHANGE_STALL_TIMEOUT_MS,
    private val firstByteTimeoutMs: Long = DEFAULT_FIRST_BYTE_TIMEOUT_MS,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val delayFn: suspend (Long) -> Unit = { durationMs -> delay(durationMs) },
) {
    fun startSession(
        watchMirror: Boolean,
        ttfbTimeoutMs: Long? = null,
        onCancelCall: () -> Unit,
    ): Session =
        Session(
            clock = clock,
            networkGenerationProvider = networkGenerationProvider,
            proxyFlow = proxyFlow,
            routePlanFlow = routePlanFlow,
            watchMirror = watchMirror,
            normalStallTimeoutMs = normalStallTimeoutMs,
            networkChangeStallTimeoutMs = networkChangeStallTimeoutMs,
            firstByteTimeoutMs = ttfbTimeoutMs ?: firstByteTimeoutMs,
            pollIntervalMs = pollIntervalMs,
            delayFn = delayFn,
            onCancelCall = onCancelCall,
        )

    @Suppress("LongParameterList")
    class Session internal constructor(
        private val clock: MonotonicClock,
        private val networkGenerationProvider: () -> Long,
        private val proxyFlow: StateFlow<ProxyConfig?>,
        private val routePlanFlow: StateFlow<RoutePlanSnapshot>,
        private val watchMirror: Boolean,
        private val normalStallTimeoutMs: Long,
        private val networkChangeStallTimeoutMs: Long,
        private val firstByteTimeoutMs: Long,
        private val pollIntervalMs: Long,
        private val delayFn: suspend (Long) -> Unit,
        private val onCancelCall: () -> Unit,
    ) {
        private val initialNetworkGen = networkGenerationProvider()
        private val initialProxy = proxyFlow.value
        private val initialRoutingSignature = routePlanFlow.value.routingSignature()
        private val lastProgressMs = AtomicLong(clock.nowMs())
        private val hasReceivedBytes = AtomicReference(false)
        private val reasonRef = AtomicReference<StallInterruptReason?>(null)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        init {
            scope.launch {
                proxyFlow.collect { updated ->
                    if (updated != initialProxy) {
                        trigger(StallInterruptReason.ProxyOrMirrorChanged)
                    }
                }
            }
            if (watchMirror) {
                scope.launch {
                    routePlanFlow.collect { updated ->
                        if (updated.routingSignature() != initialRoutingSignature) {
                            trigger(StallInterruptReason.ProxyOrMirrorChanged)
                        }
                    }
                }
            }
            scope.launch {
                runStallLoop()
            }
        }

        fun onBytesReceived(byteCount: Int) {
            if (byteCount > 0) {
                lastProgressMs.set(clock.nowMs())
                hasReceivedBytes.set(true)
            }
        }

        fun interruptReason(): StallInterruptReason? = reasonRef.get()

        fun stop() {
            scope.cancel()
        }

        private suspend fun runStallLoop() {
            while (reasonRef.get() == null) {
                val triggered = evaluateStallReason()
                if (triggered != null) {
                    trigger(triggered)
                } else {
                    delayFn(pollIntervalMs)
                }
            }
        }

        private fun evaluateStallReason(): StallInterruptReason? {
            if (hasConfigChanged()) return StallInterruptReason.ProxyOrMirrorChanged
            // Read before the clock: a first byte in between must not measure the long wait for it with the short limit.
            val stallTimeoutMs = if (hasReceivedBytes.get()) normalStallTimeoutMs else firstByteTimeoutMs
            val idleMs = (clock.nowMs() - lastProgressMs.get()).coerceAtLeast(0L)
            val networkChanged = networkGenerationProvider() != initialNetworkGen
            return when {
                networkChanged && idleMs >= networkChangeStallTimeoutMs -> StallInterruptReason.NetworkGenerationReconnect
                !networkChanged && idleMs >= stallTimeoutMs -> StallInterruptReason.StallTimeout
                else -> null
            }
        }

        private fun hasConfigChanged(): Boolean =
            proxyFlow.value != initialProxy ||
                (watchMirror && routePlanFlow.value.routingSignature() != initialRoutingSignature)

        private fun trigger(reason: StallInterruptReason) {
            if (reasonRef.compareAndSet(null, reason)) {
                onCancelCall()
            }
        }
    }

    companion object {
        const val DEFAULT_NORMAL_STALL_TIMEOUT_MS = 10_000L
        const val DEFAULT_FIRST_BYTE_TIMEOUT_MS = 30_000L
        const val DEFAULT_INTERMEDIATE_TTFB_TIMEOUT_MS = 10_000L
        const val DEFAULT_NETWORK_CHANGE_STALL_TIMEOUT_MS = 1_500L
        const val DEFAULT_POLL_INTERVAL_MS = 100L
        const val MAX_EXEMPT_NETWORK_RECONNECTS = 2
    }
}
