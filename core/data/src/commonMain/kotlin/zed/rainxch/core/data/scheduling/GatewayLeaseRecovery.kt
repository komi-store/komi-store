package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import java.util.concurrent.atomic.AtomicBoolean

internal fun DefaultNetworkGateway.releaseActiveLeaseLocked(lease: NetworkGateway.Lease) {
    val record = ledger.releaseLease(lease.id, disposeHandle = true) ?: return
    val nowMs = monotonicClock.nowMs()
    if (!record.isControlPool) {
        recordPoolProgressLocked(record.isStaticMediaMux, nowMs)
    }
    if (record.isZombie && record.trafficClass != NetworkTrafficClass.MediaProbe) {
        channelGate.onZombieChanged(record.host, delta = -1, crashed = false, nowMs = nowMs)
    }
    pumpAndNotifyLocked(nowMs)
}

internal suspend fun <T> DefaultNetworkGateway.runLeaseWithZombieGuard(
    lease: NetworkGateway.Lease,
    onGranted: () -> Unit,
    block: suspend () -> T,
): T {
    val released = AtomicBoolean(false)
    try {
        return coroutineScope {
            val watcher =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!released.get()) scheduleZombieMonitor(lease.id)
                    }
                }
            try {
                onGranted()
                block()
            } finally {
                released.set(true)
                watcher.cancel()
                withContext(NonCancellable) { release(lease) }
            }
        }
    } finally {
        if (!released.get()) {
            released.set(true)
            withContext(NonCancellable) { release(lease) }
        }
    }
}

// Terminal lease recovery is deliberately separate from cancellation-driven zombie monitoring:
// when a holder Job truly terminates, any lease it still owns is reclaimed exactly once here.
internal fun DefaultNetworkGateway.recoverLeakedLease(leaseId: Long) {
    // A completion callback runs synchronously when the holder Job ends; reclaim the slot right
    // away when the mutex is free so callers observing Job completion immediately see the slot.
    if (mutex.tryLock()) {
        try {
            recoverLeakedLeaseLocked(leaseId)
        } finally {
            mutex.unlock()
        }
        return
    }
    val targetScope = scope
    if (targetScope == null) {
        return
    }
    targetScope.launch {
        withContext(NonCancellable) {
            mutex.withLock { recoverLeakedLeaseLocked(leaseId) }
        }
    }
}

internal fun DefaultNetworkGateway.scheduleZombieMonitor(leaseId: Long) {
    val targetScope = scope ?: return
    targetScope.launch {
        delayFn(DefaultNetworkGateway.ZOMBIE_LEASE_TIMEOUT_MS)
        withContext(NonCancellable) {
            mutex.withLock { monitorZombieLeaseLocked(leaseId) }
        }
    }
}

// Lets cross-scope streaming holders (Coil) request the same gateway-scope 5s zombie backstop
// without exposing DefaultNetworkGateway internals through the public NetworkGateway contract.
internal fun NetworkGateway.scheduleLeaseZombieMonitor(lease: NetworkGateway.Lease) {
    val activeGateway = this as? DefaultNetworkGateway ?: return
    activeGateway.scheduleZombieMonitor(lease.id)
}

internal fun DefaultNetworkGateway.monitorZombieLeaseLocked(leaseId: Long) {
    val record = ledger.activeLease(leaseId) ?: return
    if (record.isZombie) return
    record.isZombie = true
    val nowMs = monotonicClock.nowMs()
    val isMedia = record.trafficClass == NetworkTrafficClass.MediaProbe
    if (isMedia) {
        ledger.reclaimZombieLease(leaseId)
        recordPoolProgressLocked(record.isStaticMediaMux, nowMs)
    } else {
        channelGate.onZombieChanged(record.host, delta = 1, crashed = false, nowMs = nowMs)
    }
    NetworkGatewayDiagnostics.reportFallback(
        reporter = reporter,
        fallbackKind = "StopTimedOut",
        severity = DiagnosticSeverity.WARN,
        outcome = if (isMedia) "reclaimed" else "zombie",
        host = record.host,
        detailCode = if (isMedia) "mediaLeaseZombie" else "leaseZombie",
        operationId = record.operationId,
        parentOperationId = record.parentOperationId,
        stage = "network-lease",
        extraData =
            mapOf(
                "leaseId" to leaseId.toString(),
                "trafficClass" to record.trafficClass.name,
            ),
    )
    refreshStatusLocked(nowMs)
    wakeNextWaitersLocked()
    availabilitySignalsMutable.tryEmit(Unit)
}

internal fun DefaultNetworkGateway.recoverLeakedLeaseLocked(leaseId: Long) {
    val record = ledger.releaseLease(leaseId, disposeHandle = false) ?: return
    val nowMs = monotonicClock.nowMs()
    if (!record.isControlPool) {
        recordPoolProgressLocked(record.isStaticMediaMux, nowMs)
    }
    if (record.isZombie && record.trafficClass != NetworkTrafficClass.MediaProbe) {
        val wasSuspended =
            channelGate.readOnlyHealth(record.host, nowMs).state == ChannelGate.HealthState.Suspended
        channelGate.onZombieChanged(
            host = record.host,
            delta = -1,
            crashed = true,
            nowMs = nowMs,
        )
        if (
            !wasSuspended &&
            channelGate.readOnlyHealth(record.host, nowMs).state == ChannelGate.HealthState.Suspended
        ) {
            reportChannelBanTripped(record.host)
        }
    }
    if (!record.isZombie) {
        NetworkGatewayDiagnostics.reportFallback(
            reporter = reporter,
            fallbackKind = "LeaseLeakRecovered",
            severity = DiagnosticSeverity.ERROR,
            host = record.host,
            operationId = record.operationId,
            parentOperationId = record.parentOperationId,
            stage = "network-lease",
            extraData = mapOf("leaseId" to leaseId.toString()),
        )
    }
    refreshStatusLocked(nowMs)
    wakeNextWaitersLocked()
    availabilitySignalsMutable.tryEmit(Unit)
}
