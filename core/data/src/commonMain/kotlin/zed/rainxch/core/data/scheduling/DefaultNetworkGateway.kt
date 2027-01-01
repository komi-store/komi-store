package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.network.isBackgroundRequestActive
import zed.rainxch.core.data.scheduling.NetworkGateway.Admission
import zed.rainxch.core.data.scheduling.NetworkGateway.Lease
import zed.rainxch.core.data.scheduling.NetworkGateway.LeaseOutcome
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.scheduling.DynamicSourceProfile
import zed.rainxch.core.domain.scheduling.DynamicSourceRegistrationResult
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.SceneRegistry
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import kotlin.concurrent.Volatile

// Single admission boundary enforcing ControlPool + 4-pool elastic DataPool bulkheads, AuthFreeze,
// 3-state per-host health gates, direct in-lock lease grants, and a single algebraic timer.
@Suppress("TooManyFunctions", "LongParameterList", "TooGenericExceptionCaught")
internal class DefaultNetworkGateway(
    private val cooldownSource: EgressCooldownSource,
    internal val monotonicClock: MonotonicClock,
    internal val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
    internal val scope: CoroutineScope? = null,
    private val channelProber: ChannelGate.Prober = ChannelGate.Prober { false },
    private val connectivityJudge: ConnectivityJudge = ConnectivityJudge { ConnectivityJudge.Verdict.Online },
    initialConfig: NetworkGatewayConfig = NetworkGatewayConfig(),
    internal val delayFn: suspend (Long) -> Unit = { durationMs -> delay(durationMs) },
    internal val sceneRegistry: SceneRegistry? = null,
) : NetworkGateway {
    internal val mutex = Mutex()
    internal val configState = MutableStateFlow(initialConfig.validated() ?: NetworkGatewayConfig())
    internal val availabilitySignalsMutable =
        MutableSharedFlow<Unit>(extraBufferCapacity = SIGNAL_BUFFER_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    internal val ledger = GatewayBucketLedger(::recoverLeakedLease)
    internal val channelGate = ChannelGate()
    internal val connectivity = GatewayConnectivityTracker()
    internal val dynamicRegistry = DynamicSourceRegistry()
    private val statusTracker = GatewayStatusTracker()
    internal val cooldownAndFreeze = GatewayCooldownAndFreezeTracker(cooldownSource, monotonicClock, reporter)
    private val waitQueue = GatewayWaitQueue(this)

    private var observedSleepWakeGen = monotonicClock.sleepWakeGeneration.value
    private var observedProxySignal = ProxyManager.networkChangeSignal.value

    @Volatile
    private var networkGen = 0L

    @Volatile
    private var windowOpensAtMs: Long? = null
    private var timerJob: Job? = null
    private var scheduledWakeAtMs: Long? = null
    private var anonymousDirectRestricted = false
    private val warnedUnboundUiKeys = HashSet<String>()

    init {
        val credGenFlow = cooldownSource.credentialChangeGeneration
        if (scope != null && credGenFlow != null) {
            var lastObservedGen = credGenFlow.value
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                credGenFlow.collect { gen ->
                    if (gen != lastObservedGen) {
                        lastObservedGen = gen
                        notifyCredentialsChanged()
                    }
                }
            }
        }
    }

    override val config: NetworkGatewayConfig get() = configState.value
    override val availabilitySignals: SharedFlow<Unit> = availabilitySignalsMutable.asSharedFlow()
    override val statusFlow: StateFlow<GatewayUiStatus> = statusTracker.statusFlow
    override val networkGeneration: Long get() = networkGen

    override fun currentMonotonicMs(): Long = monotonicClock.nowMs()

    override fun requestWindowOpensAtMs(): Long? = windowOpensAtMs

    override fun githubCredentialGroup(): String = cooldownSource.githubCredentialGroup()

    override fun forgejoCredentialGroup(host: String): String = cooldownSource.forgejoCredentialGroup(host)

    override fun isOfflineSuspended(): Boolean = connectivity.offlineSuspended

    override fun dynamicSourceProfile(sourceKey: String): DynamicSourceProfile? = dynamicRegistry.profileForSourceKey(sourceKey)

    override fun activeCountForSource(sourceKey: String): Int = ledger.activeCountForSource(sourceKey)

    override fun hasActiveForegroundWork(): Boolean = ledger.hasActiveForegroundWork()

    override fun hasActiveAuthFreeze(): Boolean = cooldownAndFreeze.hasActiveFreeze()

    override fun isAuthFreezeBlocking(egress: NetworkEgress): Boolean = cooldownAndFreeze.isAuthFrozenFor(egress)

    override fun clearIceBreakScope(scopeKey: String) = connectivity.clearIceBreakScope(scopeKey)

    override fun isSourceSuspended(sourceKey: String): Boolean =
        channelGate.readOnlyHealth(sourceKey, monotonicClock.nowMs()).state == ChannelGate.HealthState.Suspended

    override fun effectiveCapForSource(
        sourceKey: String,
        host: String,
    ): Int = effectiveCapFor(sourceKey, host, monotonicClock.nowMs())

    internal fun pendingWaiterCountForTest(): Int = waitQueue.pendingWaiterCount()

    internal fun wakeNextWaitersLocked() = waitQueue.pumpLocked(monotonicClock.nowMs())

    internal fun recordPoolProgressLocked(
        isStaticMediaMux: Boolean,
        nowMs: Long,
    ) = waitQueue.recordPoolProgressLocked(isStaticMediaMux, nowMs)

    internal fun isStaticMediaMuxCandidateLocked(egress: NetworkEgress): Boolean =
        ledger.isStaticMediaMuxCandidate(egress, configState.value, channelGate.hasEntry(egress.host))

    internal fun reportChannelBanTripped(host: String) = NetworkGatewayDiagnostics.reportChannelBanTripped(reporter, host, networkGen)

    internal suspend fun channelSnapshot(host: String): ChannelGate.Snapshot =
        mutex.withLock { channelGate.snapshot(host, syncClockAndFencesLocked().first) }

    override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean =
        mutex.withLock {
            val validated = config.validated()
            if (validated == null) {
                NetworkGatewayDiagnostics.reportConfigRejected(reporter, config.version)
                false
            } else {
                configState.value = validated
                pumpAndNotifyLocked(syncClockAndFencesLocked().first)
                true
            }
        }

    override suspend fun registerDynamicSource(profile: DynamicSourceProfile): DynamicSourceRegistrationResult =
        mutex.withLock {
            dynamicRegistry.register(profile, reporter).also { res ->
                if (res is DynamicSourceRegistrationResult.Registered) {
                    waitQueue.pumpLocked(monotonicClock.nowMs())
                    availabilitySignalsMutable.tryEmit(Unit)
                }
            }
        }

    override suspend fun unregisterDynamicSource(sourceId: String): Boolean =
        mutex.withLock { dynamicRegistry.unregister(sourceId).also { if (it) pumpAndNotifyLocked(monotonicClock.nowMs()) } }

    override suspend fun admit(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
    ): Admission =
        mutex
            .withLock {
                val nowMs = syncBeforeEntryLocked()
                val holder = currentCoroutineContext()[Job]
                tryAdmitLocked(egress, context, holder, nowMs, true).also { refreshStatusLocked(nowMs) }
            }.also { announceRateLimit(egress, context, it) }

    override suspend fun <T> withLease(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        onWait: (TaskWaitReason) -> Unit,
        onGranted: () -> Unit,
        block: suspend () -> T,
    ): LeaseOutcome<T> =
        when (val grant = waitQueue.awaitLease(egress, context, onWait)) {
            is LeaseOutcome.Refused -> {
                announceRateLimit(egress, context, grant.admission)
                LeaseOutcome.Refused(offlineBeforeSignIn(grant.admission))
            }

            is LeaseOutcome.Executed -> {
                LeaseOutcome.Executed(useGrantedLease(grant.value, onGranted) { block() })
            }
        }

    private suspend fun announceRateLimit(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        admission: Admission,
    ) {
        if (admission !is Admission.FailFast || admission.code != FailureCode.CooldownActive) return
        val isSpare = context.effectiveDemand() == TaskDemand.SpareCapacityOnly
        if (isSpare || currentCoroutineContext().isBackgroundRequestActive()) return
        cooldownSource.announceExhausted(egress, monotonicClock.nowMs())
    }

    // An anonymous GitHub request is refused before it reaches the network, so no failure ever reports a lost connection.
    private suspend fun offlineBeforeSignIn(refusal: Admission): Admission {
        if (refusal !is Admission.FailFast || refusal.code != FailureCode.AuthRequired) return refusal
        val start = mutex.withLock { GatewayConnectivityTracker.RejudgeStart(null, networkGen, connectivity.currentEpoch(), false) }
        val isOnline = connectivity.judgeWithTimeout(connectivityJudge) == ConnectivityJudge.Verdict.Online
        if (!isOnline) finishConnectivity(start, ConnectivityJudge.Verdict.Offline)
        return if (isOnline) refusal else Admission.FailFast(FailureCode.NetworkUnreachable, reason = "offlineSuspended")
    }

    override suspend fun <T> useGrantedLease(
        lease: Lease,
        onGranted: () -> Unit,
        block: suspend () -> T,
    ): T = runLeaseWithZombieGuard(lease, onGranted, block)

    override suspend fun awaitGrant(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        onWait: (TaskWaitReason) -> Unit,
        leaseHolderJob: Job?,
    ): LeaseOutcome<Lease> = waitQueue.awaitLease(egress, context, onWait, holderJobOverride = leaseHolderJob)

    override suspend fun reevaluateWaiters() =
        mutex.withLock {
            val nowMs = syncClockAndFencesLocked().first
            waitQueue.clearDeferredReadinessLocked(nowMs)
            pumpAndNotifyLocked(nowMs)
        }

    override suspend fun release(lease: Lease) = withContext(NonCancellable) { mutex.withLock { releaseActiveLeaseLocked(lease) } }

    override suspend fun reportSignal(
        egress: NetworkEgress,
        signal: AdapterSignal,
        context: NetworkAttemptContext?,
    ) {
        var pendingProbe: ChannelGate.PendingProbe? = null
        var connectivityProbe: GatewayConnectivityTracker.RejudgeStart? = null
        mutex.withLock {
            val nowMs = syncClockAndFencesLocked().first
            if (egress.trafficClass == NetworkTrafficClass.MediaProbe) {
                if (cooldownAndFreeze.handleMediaSignal(egress, signal, context, nowMs, connectivity, channelGate)) {
                    waitQueue.pumpLocked(nowMs)
                }
                refreshStatusLocked(nowMs)
            } else {
                if (signal is AdapterSignal.Ok) {
                    cooldownAndFreeze.clearHeaderlessStrikes(egress)
                }
                val fx =
                    channelGate.applyBusinessSignal(egress, signal, context, nowMs, networkGen, connectivity, cooldownAndFreeze, reporter)
                if (fx.clearAnonRestricted) anonymousDirectRestricted = false
                if (fx.emitAvailability) availabilitySignalsMutable.tryEmit(Unit)
                if (fx.checkConnectivityFailure) {
                    connectivity.recordConnectivityFailure(egress.host, nowMs)?.let { c ->
                        connectivityProbe = GatewayConnectivityTracker.RejudgeStart(c, networkGen, connectivity.currentEpoch(), false)
                    }
                }
                if (fx.claimPiggyback) pendingProbe = claimBanPoolProbeLocked(egress.host, nowMs)
                waitQueue.pumpLocked(nowMs)
                refreshStatusLocked(nowMs)
            }
        }
        pendingProbe?.let(::launchChannelProbe)
        connectivityProbe?.let { s ->
            connectivity.runJudgementSafely(connectivityJudge, { finishConnectivity(s, it) }, { finishConnectivity(s, null) })
        }
    }

    override suspend fun acquireAuthFreeze(
        scope: AuthFreezeLease.Scope,
        timeoutMs: Long,
    ): AuthFreezeLease {
        val record =
            mutex.withLock {
                val nowMs = syncClockAndFencesLocked().first
                val ctrl = ledger.activeControlCount
                val rec = cooldownAndFreeze.createFreeze(scope, nowMs, timeoutMs.coerceAtLeast(1L), ctrl, configState.value)
                rec.also { refreshStatusLocked(nowMs) }
            }
        return cooldownAndFreeze.buildFreezeLease(record) { id ->
            withContext(NonCancellable) {
                mutex.withLock {
                    if (cooldownAndFreeze.releaseFreeze(id, ledger.activeControlCount, configState.value)) {
                        pumpAndNotifyLocked(monotonicClock.nowMs())
                    }
                }
            }
        }
    }

    override suspend fun onNetworkGenerationChanged() = notifyNetworkChanged("networkChanged")

    override suspend fun notifyNetworkChanged(reason: String) =
        mutex.withLock {
            observedProxySignal = ProxyManager.networkChangeSignal.value
            val nowMs = syncClockAndFencesLocked().first
            advanceNetworkGenerationLocked()
            if (reason != ProxyManager.REASON_MIRROR_CHANGED) {
                ProxyManager.clearAllStickyRoutes()
                cooldownSource.clearNonAccountCooldowns()
            }
            waitQueue.clearDeferredReadinessLocked(nowMs)
            NetworkGatewayDiagnostics.reportNetworkGenerationAdvanced(reporter, reason, networkGen, ProxyManager.proxyTypeSummary())
            pumpAndNotifyLocked(nowMs)
        }

    override suspend fun notifyCredentialsChanged() =
        mutex.withLock {
            val nowMs = syncClockAndFencesLocked().first
            if (!cooldownSource.githubCredentialGroup().endsWith(ANON_SUFFIX)) anonymousDirectRestricted = false
            waitQueue.clearDeferredReadinessLocked(nowMs)
            pumpAndNotifyLocked(nowMs)
        }

    override suspend fun resetSoftState() =
        mutex.withLock {
            val nowMs = syncClockAndFencesLocked().first
            channelGate.resetSoftState()
            connectivity.resetSoftState()
            anonymousDirectRestricted = false
            cooldownAndFreeze.clearNonAccountCooldowns()
            cooldownSource.clearNonAccountCooldowns()
            val sev = DiagnosticSeverity.WARN
            NetworkGatewayDiagnostics.reportFallback(reporter, "SoftStateReset", sev, "reset", stage = "network-gateway")
            waitQueue.clearDeferredReadinessLocked(nowMs)
            pumpAndNotifyLocked(nowMs)
        }

    @Suppress("ReturnCount")
    internal fun tryAdmitLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        holderJob: Job?,
        nowMs: Long,
        recordWait: Boolean,
    ): Admission {
        val pool = if (egress.trafficClass == NetworkTrafficClass.AuthControl) POOL_CONTROL else POOL_DATA
        val invalid =
            when {
                !context.isComplete -> "missingContext" to DiagnosticSeverity.ERROR
                holderJob?.isActive == false -> "holderCancelled" to DiagnosticSeverity.WARN
                else -> null
            }
        if (invalid != null) {
            return Admission.FailFast(FailureCode.Unexpected, reason = invalid.first).also {
                NetworkGatewayDiagnostics.reportGatewayAdmission(this, egress, context, pool, it, true, null, invalid.second)
            }
        }
        if (egress.trafficClass != NetworkTrafficClass.AuthControl) {
            checkSceneResidencyLocked(egress, context, pool)?.let { return it }
        }
        return when (egress.trafficClass) {
            NetworkTrafficClass.AuthControl -> {
                ledger.reserveControlPool(egress, context, configState.value, holderJob).also {
                    NetworkGatewayDiagnostics.reportGatewayAdmission(this, egress, context, POOL_CONTROL, it, recordWait)
                }
            }

            NetworkTrafficClass.MediaProbe -> {
                tryAdmitMediaLocked(egress, context, nowMs, holderJob, recordWait)
            }

            else -> {
                tryAdmitBusinessLocked(egress, context, nowMs, holderJob, recordWait)
            }
        }
    }

    private fun checkSceneResidencyLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        pool: String,
    ): Admission? {
        val registry = sceneRegistry ?: return null
        val residency = context.effectiveResidency()
        var refusal: Admission? = null
        if (residency is RequestResidency.SceneBound && registry.isDeactivated(residency.ticket)) {
            refusal =
                Admission.FailFast(FailureCode.Unexpected, reason = "sceneDeactivated").also {
                    NetworkGatewayDiagnostics.reportGatewayAdmission(this, egress, context, pool, it, true)
                }
        } else if (residency == RequestResidency.Unspecified && warnedUnboundUiKeys.add("${context.owner}|${egress.source.name}")) {
            NetworkGatewayDiagnostics.reportFallback(
                reporter = reporter,
                fallbackKind = "UnboundUiRequestDetected",
                severity = DiagnosticSeverity.WARN,
                outcome = "unbound",
                host = egress.host,
                detailCode = "missingResidency",
                operationId = context.operationId,
                parentOperationId = context.parentOperationId,
                stage = "network-admission",
                extraData = mapOf("owner" to context.owner, "source" to egress.source.name),
            )
        }
        return refusal
    }

    @Suppress("ReturnCount")
    private fun tryAdmitMediaLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        nowMs: Long,
        holderJob: Job?,
        recordWait: Boolean,
    ): Admission {
        val pool = DataPoolKind.MediaProbe.wireName
        val offlineBreak = connectivity.offlineSuspended
        if (offlineBreak && !connectivity.canIceBreak(context, OFFLINE_ICE_BREAK_KEY)) {
            if (scope != null) connectivity.claimOfflineRejudgeOnDemand(nowMs, networkGen)?.let(::launchOfflineRejudge)
            return Admission.FailFast(FailureCode.NetworkUnreachable, reason = "offlineSuspended").also {
                NetworkGatewayDiagnostics.reportGatewayAdmission(this, egress, context, pool, it, true)
            }
        }
        val cd = cooldownAndFreeze.evaluateCooldown(egress, context, nowMs, connectivity.canIceBreak(context, egress.host))
        cd.refusal?.let {
            NetworkGatewayDiagnostics.reportGatewayAdmission(this, egress, context, pool, it, recordWait)
            return it
        }
        val cfg = configState.value
        val decision =
            ledger.tryAdmitMediaLease(egress, context, cfg, cfg.hostCap(egress.host), channelGate.hasEntry(egress.host), nowMs, holderJob)
        if (decision is Admission.Grant) {
            val isStatic = ledger.activeLease(decision.lease.id)?.isStaticMediaMux == true
            waitQueue.recordPoolProgressLocked(isStaticMediaMux = isStatic, nowMs = nowMs)
            if (offlineBreak) connectivity.consumeOfflineIceBreak(context, OFFLINE_ICE_BREAK_KEY)
            if (cd.bypassedSoftCooldown) connectivity.markIceBreakUsed(context, egress.host)
        } else {
            NetworkGatewayDiagnostics.reportGatewayAdmission(this, egress, context, pool, decision, recordWait)
        }
        return decision
    }

    @Suppress("ReturnCount")
    private fun tryAdmitBusinessLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        nowMs: Long,
        holderJob: Job?,
        recordWait: Boolean,
    ): Admission {
        val cfg = configState.value
        val (allow, refusal, chState) = precheckBusinessLocked(egress, context, cfg, nowMs, allowSideEffects = true)
        if (refusal != null) {
            NetworkGatewayDiagnostics.reportGatewayAdmission(this, egress, context, POOL_DATA, refusal, recordWait, chState)
            return refusal
        }
        val cd = cooldownAndFreeze.evaluateCooldown(egress, context, nowMs, connectivity.canIceBreak(context, egress.host))
        val gateAllow = requireNotNull(allow)
        cd.refusal?.let {
            NetworkGatewayDiagnostics.reportGatewayAdmission(this, egress, context, POOL_DATA, it, recordWait, gateAllow.state.wireName)
            return it
        }
        val pool = GatewayPoolLedger.resolvePool(egress.trafficClass, context.effectiveDemand())
        val profile = dynamicRegistry.profileForSourceKey(egress.sourceKey)
        val frozen = cooldownAndFreeze.isAuthFrozenFor(egress)
        val decision =
            ledger.tryAdmitBusinessLease(egress, context, pool, cfg, profile, gateAllow.effectiveHostCap, frozen, nowMs, holderJob)
        if (decision is Admission.Grant) {
            waitQueue.recordPoolProgressLocked(isStaticMediaMux = false, nowMs = nowMs)
            channelGate.touchEntry(egress.host, nowMs)
            if (gateAllow.brokeIce) {
                channelGate.applyIceBreak(egress.host, nowMs)
                connectivity.markIceBreakUsed(context, egress.host)
            }
            if (connectivity.offlineSuspended) connectivity.consumeOfflineIceBreak(context, OFFLINE_ICE_BREAK_KEY)
            if (cd.bypassedSoftCooldown) connectivity.markIceBreakUsed(context, egress.host)
        }
        if (decision is Admission.DeferUntil) {
            windowOpensAtMs = maxOf(windowOpensAtMs ?: decision.monotonicAtMs, decision.monotonicAtMs)
        }
        val isFreeze = decision is Admission.WaitSignal && decision.bucketId == AUTH_FREEZE_BUCKET_ID
        val repPool = if (isFreeze) POOL_DATA else pool.wireName
        NetworkGatewayDiagnostics.reportGatewayAdmission(this, egress, context, repPool, decision, recordWait, gateAllow.state.wireName)
        return decision
    }

    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private fun precheckBusinessLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        cfg: NetworkGatewayConfig,
        nowMs: Long,
        allowSideEffects: Boolean,
    ): Triple<ChannelGate.AdmitCheck.Allow?, Admission?, String?> {
        if (connectivity.offlineSuspended && !connectivity.canIceBreak(context, OFFLINE_ICE_BREAK_KEY)) {
            if (allowSideEffects && scope != null) {
                connectivity.claimOfflineRejudgeOnDemand(nowMs, networkGen)?.let(::launchOfflineRejudge)
            }
            return Triple(null, Admission.FailFast(FailureCode.NetworkUnreachable, reason = "offlineSuspended"), null)
        }
        val anonGh = egress.host == GITHUB_API_HOST && egress.credentialGroup.endsWith(ANON_SUFFIX)
        if (anonGh && egress.source != NetworkSource.UpdateCheck) {
            if (allowSideEffects) anonymousDirectRestricted = true
            return Triple(null, Admission.FailFast(FailureCode.AuthRequired, reason = "anonDirectRestricted"), null)
        }
        if (channelGate.totalActiveZombies() >= cfg.globalMaxConcurrent) {
            return Triple(null, Admission.FailFast(FailureCode.ResourceStuck, reason = "poolSaturatedByZombies"), null)
        }
        val canBreak = connectivity.canIceBreak(context, egress.host)
        val cap = cfg.hostCap(egress.host)
        val isDownload = egress.trafficClass == NetworkTrafficClass.BulkTransfer
        val check =
            channelGate.evaluate(
                ChannelGate.AdmitRequest(egress.host, cap, nowMs, canBreak, context.effectiveDemand(), egress.source, isDownload),
            )
        if (check !is ChannelGate.AdmitCheck.Allow) {
            if (allowSideEffects && check is ChannelGate.AdmitCheck.Suspended && scope != null) {
                val blocked = cooldownAndFreeze.isHostCooldownBlocked(egress.host, nowMs)
                channelGate.claimDueSelfWakeProbe(egress.host, nowMs, networkGen, blocked)?.let(::launchChannelProbe)
            }
            val wire = if (check is ChannelGate.AdmitCheck.Suspended) ChannelGate.HealthState.Suspended.wireName else null
            return Triple(null, channelGate.mapRefusal(check, context.hasNextHop), wire)
        }
        return Triple(check, null, check.state.wireName)
    }

    @Suppress("ReturnCount")
    internal fun checkWaiterSweepDecisionLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        nowMs: Long,
    ): Pair<Admission, String?>? {
        if (!context.isComplete) return Admission.FailFast(FailureCode.Unexpected, reason = "missingContext") to null
        if (egress.trafficClass == NetworkTrafficClass.AuthControl) return null
        val canBreak = connectivity.canIceBreak(context, egress.host)
        if (egress.trafficClass == NetworkTrafficClass.MediaProbe) {
            val refusal =
                if (connectivity.offlineSuspended && !connectivity.canIceBreak(context, OFFLINE_ICE_BREAK_KEY)) {
                    Admission.FailFast(FailureCode.NetworkUnreachable, reason = "offlineSuspended")
                } else {
                    cooldownAndFreeze.evaluateCooldown(egress, context, nowMs, canBreak).refusal
                }
            return refusal?.let { it to null }
        }
        val (_, gateRefusal, chState) = precheckBusinessLocked(egress, context, configState.value, nowMs, allowSideEffects = false)
        val refusal = gateRefusal ?: cooldownAndFreeze.evaluateCooldown(egress, context, nowMs, canBreak).refusal
        return refusal?.let { it to chState }
    }

    internal fun effectiveCapFor(
        egress: NetworkEgress,
        nowMs: Long,
    ): Int {
        val isDownload = egress.trafficClass == NetworkTrafficClass.BulkTransfer
        return effectiveCapFor(egress.sourceKey.ifBlank { egress.host }, egress.host, nowMs, isDownload)
    }

    private fun effectiveCapFor(
        sourceKey: String,
        host: String,
        nowMs: Long,
        isDownload: Boolean = false,
    ): Int {
        if (connectivity.offlineSuspended) return 0
        val blocked = cooldownAndFreeze.isHostCooldownBlocked(host, nowMs)
        return SourceConcurrencyPolicy.effectiveCap(
            sourceKey,
            host,
            configState.value,
            dynamicRegistry,
            channelGate,
            blocked,
            nowMs,
            isDownload,
        )
    }

    internal fun syncBeforeEntryLocked(): Long {
        val (nowMs, syncUnlocked) = syncClockAndFencesLocked()
        val timeUnlocked = syncUnlocked || waitQueue.hasDueDeferredWaiter(nowMs) || ledger.pruneExpiredWindows(nowMs)
        if (timeUnlocked && waitQueue.hasWaiters()) waitQueue.pumpLocked(nowMs)
        return nowMs
    }

    private fun syncClockAndFencesLocked(): Pair<Long, Boolean> {
        val nowMs = monotonicClock.nowMs()
        var unlocked = false
        val sleepGen = monotonicClock.sleepWakeGeneration.value
        if (sleepGen != observedSleepWakeGen) {
            observedSleepWakeGen = sleepGen
            advanceNetworkGenerationLocked()
            unlocked = true
            NetworkGatewayDiagnostics.reportSleepWakeCompensation(reporter, monotonicClock.lastSleepCompensationDeltaMs(), networkGen)
            availabilitySignalsMutable.tryEmit(Unit)
        }
        val proxySignal = ProxyManager.networkChangeSignal.value
        if (proxySignal != observedProxySignal) {
            observedProxySignal = proxySignal
            val reason = ProxyManager.lastNetworkChangeReason
            advanceNetworkGenerationLocked()
            if (reason != ProxyManager.REASON_MIRROR_CHANGED) {
                ProxyManager.clearAllStickyRoutes()
                cooldownSource.clearNonAccountCooldowns()
            }
            waitQueue.clearDeferredReadinessLocked(nowMs)
            unlocked = true
            NetworkGatewayDiagnostics.reportNetworkGenerationAdvanced(reporter, reason, networkGen, ProxyManager.proxyTypeSummary())
            availabilitySignalsMutable.tryEmit(Unit)
        }
        val (freezeExpired, adapterExpired) = cooldownAndFreeze.syncExpired(nowMs)
        if (freezeExpired) availabilitySignalsMutable.tryEmit(Unit)
        if (freezeExpired || adapterExpired || channelGate.expireBansIfDue(nowMs)) unlocked = true
        return nowMs to unlocked
    }

    internal fun pumpAndNotifyLocked(nowMs: Long) {
        waitQueue.pumpLocked(nowMs)
        refreshStatusLocked(nowMs)
        availabilitySignalsMutable.tryEmit(Unit)
    }

    internal fun refreshStatusLocked(nowMs: Long) {
        if (anonymousDirectRestricted && !cooldownSource.githubCredentialGroup().endsWith(ANON_SUFFIX)) {
            anonymousDirectRestricted = false
        }
        statusTracker.refreshFrom(nowMs, channelGate, connectivity, cooldownAndFreeze, anonymousDirectRestricted, networkGen)
        rescheduleTimerLocked(nowMs)
    }

    @Suppress("ReturnCount")
    internal fun rescheduleTimerLocked(nowMs: Long) {
        val targetScope = scope ?: return
        val hasDemand = waitQueue.hasWaiters() || availabilitySignalsMutable.subscriptionCount.value > 0
        val hostCooldown = { h: String -> cooldownAndFreeze.hostCooldownUntilMs(h, nowMs) }
        val chWake = channelGate.earliestAttentionAtMs(nowMs, channelGate.isProbeInFlight(), hostCooldown)
        val nextMs =
            listOfNotNull(
                waitQueue.earliestDeadlineAtMs(nowMs),
                cooldownAndFreeze.earliestDeadlineAtMs(nowMs),
                chWake,
                connectivity.earliestOfflineRejudgeAtMs(nowMs, hasDemand),
            ).minOrNull()
        if (nextMs == null) {
            timerJob?.cancel()
            timerJob = null
            scheduledWakeAtMs = null
            return
        }
        if (timerJob?.isActive == true && scheduledWakeAtMs == nextMs) return
        timerJob?.cancel()
        scheduledWakeAtMs = nextMs
        val armedAtMs = nowMs
        timerJob =
            targetScope.launch {
                delayFn((nextMs - nowMs).coerceAtLeast(1L))
                onTimerTick(armedAtMs, nextMs)
            }
    }

    private suspend fun onTimerTick(
        armedAtNowMs: Long,
        targetAtMs: Long,
    ) {
        var probeToLaunch: ChannelGate.PendingProbe? = null
        var rejudgeToLaunch: GatewayConnectivityTracker.RejudgeStart? = null
        withContext(NonCancellable) {
            mutex.withLock {
                if (scheduledWakeAtMs != targetAtMs) return@withLock
                timerJob = null
                scheduledWakeAtMs = null
                val tickNowMs = syncClockAndFencesLocked().first
                if (tickNowMs < targetAtMs) {
                    if (tickNowMs > armedAtNowMs) rescheduleTimerLocked(tickNowMs)
                    return@withLock
                }
                channelGate.expireBansIfDue(tickNowMs)
                probeToLaunch = claimBanPoolProbeLocked(excludingHost = null, nowMs = tickNowMs)
                rejudgeToLaunch = connectivity.claimScheduledOfflineRejudge(tickNowMs, networkGen)
                pumpAndNotifyLocked(tickNowMs)
            }
        }
        probeToLaunch?.let(::launchChannelProbe)
        rejudgeToLaunch?.let(::launchOfflineRejudge)
    }

    private fun advanceNetworkGenerationLocked() {
        networkGen += 1L
        connectivity.onNetworkGenerationChanged()
        channelGate.onNetworkGenerationChanged()
        cooldownAndFreeze.clearNonAccountCooldowns()
    }

    private fun claimBanPoolProbeLocked(
        excludingHost: String?,
        nowMs: Long,
    ): ChannelGate.PendingProbe? =
        scope?.let {
            val isBlocked = { h: String -> cooldownAndFreeze.isHostCooldownBlocked(h, nowMs) }
            val capOf = { h: String -> configState.value.hostCap(h) }
            channelGate.claimNextBanPoolProbe(excludingHost, nowMs, networkGen, isBlocked, capOf)
        }

    private fun launchChannelProbe(probe: ChannelGate.PendingProbe) {
        val targetScope = scope ?: return
        channelGate.launchSingleFlightProbe(targetScope, probe.host, channelProber) { ok ->
            withContext(NonCancellable) {
                mutex.withLock {
                    val nowMs = monotonicClock.nowMs()
                    if (channelGate.settleProbeResult(probe, ok, networkGen, nowMs, reporter)) pumpAndNotifyLocked(nowMs)
                }
            }
        }
    }

    private fun launchOfflineRejudge(start: GatewayConnectivityTracker.RejudgeStart) =
        scope?.let { s -> connectivity.launchJudgement(s, connectivityJudge) { finishConnectivity(start, it) } }

    private suspend fun finishConnectivity(
        start: GatewayConnectivityTracker.RejudgeStart,
        verdict: ConnectivityJudge.Verdict?,
    ) = withContext(NonCancellable) {
        mutex.withLock {
            val nowMs = monotonicClock.nowMs()
            val applied =
                if (verdict == null) {
                    connectivity.abortStart(start)
                    false
                } else {
                    connectivity.settleVerdict(start, verdict, networkGen, nowMs, channelGate, reporter)
                }
            if (applied) pumpAndNotifyLocked(nowMs) else refreshStatusLocked(nowMs)
        }
    }

    companion object {
        const val SHORT_COOLDOWN_DEFER_THRESHOLD_MS = 10_000L
        const val CONNECTIVITY_FAILURE_WINDOW_MS = 10_000L
        const val CONNECTIVITY_TRIGGER_COUNT = 3
        const val CONNECTIVITY_PROBE_COOLDOWN_MS = 30_000L
        const val CONNECTIVITY_PROBE_TIMEOUT_MS = 2_000L
        const val OFFLINE_REJUDGE_FIRST_INTERVAL_MS = 5_000L
        const val OFFLINE_REJUDGE_RETRY_INTERVAL_MS = 15_000L
        const val AUTH_FREEZE_BUCKET_ID = "fence:authFreeze"
        const val NON_SCENE_MEDIA_QUEUE_CAP = GatewayWaitQueue.NON_SCENE_MEDIA_QUEUE_CAP
        const val SCENE_ORPHAN_GRACE_MS = GatewayWaitQueue.SCENE_ORPHAN_GRACE_MS
        const val AGING_THRESHOLD_MS = GatewayWaitQueue.AGING_THRESHOLD_MS
        const val BUSINESS_QUEUE_WAIT_TIMEOUT_MS = GatewayWaitQueue.BUSINESS_QUEUE_WAIT_TIMEOUT_MS
        const val MEDIA_QUEUE_WAIT_TIMEOUT_MS = GatewayWaitQueue.MEDIA_QUEUE_WAIT_TIMEOUT_MS
        const val ZOMBIE_LEASE_TIMEOUT_MS = 5_000L
        const val GITHUB_API_HOST = "api.github.com"
        const val ANON_SUFFIX = ":anon"
        const val OFFLINE_ICE_BREAK_KEY = "*"
        private const val POOL_CONTROL = "control"
        private const val POOL_DATA = "data"
        private const val SIGNAL_BUFFER_CAPACITY = 64
    }
}
