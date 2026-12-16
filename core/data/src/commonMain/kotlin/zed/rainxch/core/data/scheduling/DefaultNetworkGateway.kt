package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.scheduling.DynamicSourceProfile
import zed.rainxch.core.domain.scheduling.DynamicSourceRegistrationResult
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.Volatile

// Single admission boundary enforcing ControlPool + 4-pool elastic DataPool bulkheads, AuthFreeze,
// 3-state per-host health gates, per-source caps, JS dynamic sources, and leak recovery.
@Suppress("TooManyFunctions", "LongParameterList", "TooGenericExceptionCaught", "LargeClass")
internal class DefaultNetworkGateway(
    private val cooldownSource: EgressCooldownSource,
    internal val monotonicClock: MonotonicClock,
    internal val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
    internal val scope: CoroutineScope? = null,
    private val channelProber: ChannelGate.Prober = ChannelGate.Prober { false },
    private val connectivityJudge: ConnectivityJudge = ConnectivityJudge { ConnectivityJudge.Verdict.Online },
    initialConfig: NetworkGatewayConfig = NetworkGatewayConfig(),
    internal val delayFn: suspend (Long) -> Unit = { durationMs -> delay(durationMs) },
) : NetworkGateway {
    internal val mutex = Mutex()
    internal val configState = MutableStateFlow(initialConfig.validated() ?: NetworkGatewayConfig())
    internal val availabilitySignalsMutable =
        MutableSharedFlow<Unit>(
            extraBufferCapacity = SIGNAL_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    internal val ledger = GatewayBucketLedger()
    internal val channelGate = ChannelGate()
    internal val connectivity = GatewayConnectivityTracker()
    internal val dynamicRegistry = DynamicSourceRegistry()
    private val statusTracker = GatewayStatusTracker()
    internal val cooldownAndFreeze = GatewayCooldownAndFreezeTracker(cooldownSource, monotonicClock, reporter)

    private var observedSleepWakeGen = monotonicClock.sleepWakeGeneration.value

    @Volatile
    private var networkGen = 0L
    private var probeInFlight = false
    private var probeAttemptId = 0L
    private var nextProbeAttemptId = 1L
    private var offlineRejudgeInFlight = false
    private var offlineRejudgeJob: Job? = null
    private var offlineRejudgeIntervalMs = OFFLINE_REJUDGE_FIRST_INTERVAL_MS
    private var channelAttentionJob: Job? = null
    private var scheduledChannelAttentionAtMs: Long? = null
    private var stalledChannelAttentionAtMs: Long? = null
    private var anonymousDirectRestricted = false
    private val waitQueue =
        GatewayWaitQueue(
            mutex = mutex,
            scope = scope,
            delayFn = delayFn,
            monotonicClock = monotonicClock,
            reporter = reporter,
            configProvider = { configState.value },
            sourceActiveCount = { sourceKey -> ledger.activeCountForSource(sourceKey) },
            isAuthFreezeBlocking = { egress -> isAuthFreezeBlocking(egress) },
            classify = { node -> classifyWaiterLocked(node) },
            admit = { egress, context, holderJob -> admitLocked(egress, context, holderJob) },
            releaseLease = { lease -> release(lease) },
            syncFences = ::syncClockAndFencesLocked,
            afterTimerLocked = {
                refreshStatusLocked(monotonicClock.nowMs())
                availabilitySignalsMutable.tryEmit(Unit)
            },
        )

    init {
        val targetScope = scope
        val credGenFlow = cooldownSource.credentialChangeGeneration
        if (targetScope != null && credGenFlow != null) {
            targetScope.launch {
                credGenFlow.drop(1).collect {
                    notifyCredentialsChanged()
                }
            }
        }
    }

    override val config: NetworkGatewayConfig get() = configState.value
    override val availabilitySignals: SharedFlow<Unit> = availabilitySignalsMutable.asSharedFlow()
    override val statusFlow: StateFlow<GatewayUiStatus> = statusTracker.statusFlow
    override val networkGeneration: Long get() = networkGen

    override fun currentMonotonicMs(): Long = monotonicClock.nowMs()

    override fun githubCredentialGroup(): String = cooldownSource.githubCredentialGroup()

    override fun forgejoCredentialGroup(host: String): String = cooldownSource.forgejoCredentialGroup(host)

    internal suspend fun channelSnapshot(host: String): ChannelGate.Snapshot =
        mutex.withLock {
            val nowMs = syncClockAndFencesLocked()
            channelGate.snapshot(host, nowMs)
        }

    override fun isOfflineSuspended(): Boolean = connectivity.offlineSuspended

    override fun isSourceSuspended(sourceKey: String): Boolean =
        channelGate.readOnlyHealth(sourceKey, monotonicClock.nowMs()).state == ChannelGate.HealthState.Suspended

    override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean =
        mutex.withLock {
            val validated = config.validated()
            if (validated == null) {
                NetworkGatewayDiagnostics.reportFallback(
                    reporter = reporter,
                    fallbackKind = "ConfigRejected",
                    severity = DiagnosticSeverity.WARN,
                    outcome = "rejected",
                    detailCode = "invalidGatewayConfig",
                    extraData = mapOf("candidateVersion" to config.version.toString()),
                )
                return@withLock false
            }
            configState.value = validated
            wakeNextWaitersLocked()
            availabilitySignalsMutable.tryEmit(Unit)
            true
        }

    override suspend fun registerDynamicSource(profile: DynamicSourceProfile): DynamicSourceRegistrationResult =
        mutex.withLock {
            val result = dynamicRegistry.register(profile, reporter)
            if (result is DynamicSourceRegistrationResult.Registered) {
                wakeNextWaitersLocked()
                availabilitySignalsMutable.tryEmit(Unit)
            }
            result
        }

    override suspend fun unregisterDynamicSource(sourceId: String): Boolean =
        mutex.withLock {
            val removed = dynamicRegistry.unregister(sourceId)
            if (removed) {
                refreshStatusLocked(monotonicClock.nowMs())
                wakeNextWaitersLocked()
                availabilitySignalsMutable.tryEmit(Unit)
            }
            removed
        }

    override fun dynamicSourceProfile(sourceKey: String): DynamicSourceProfile? = dynamicRegistry.profileForSourceKey(sourceKey)

    override fun activeCountForSource(sourceKey: String): Int = ledger.activeCountForSource(sourceKey)

    override fun hasActiveForegroundWork(): Boolean = ledger.hasActiveForegroundWork()

    override fun effectiveCapForSource(
        sourceKey: String,
        host: String,
    ): Int {
        if (connectivity.offlineSuspended) return 0
        val nowMs = monotonicClock.nowMs()
        return SourceConcurrencyPolicy.effectiveCap(
            sourceKey = sourceKey,
            host = host,
            config = configState.value,
            dynamicRegistry = dynamicRegistry,
            channelGate = channelGate,
            isCooldownBlocked = cooldownAndFreeze.isHostCooldownBlocked(host, nowMs),
            nowMs = nowMs,
        )
    }

    override suspend fun admit(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
    ): NetworkGateway.Admission = mutex.withLock { admitLocked(egress, context, currentCoroutineContext()[Job]) }

    @Suppress("ReturnCount")
    private fun admitLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        holderJob: Job?,
    ): NetworkGateway.Admission {
        val nowMs = syncClockAndFencesLocked()
        val currentConfig = configState.value
        if (!context.isComplete) {
            val refusal = NetworkGateway.Admission.FailFast(FailureCode.Unexpected, reason = "missingContext")
            emitAdmission(egress, context, currentConfig, poolName(egress), refusal, DiagnosticSeverity.ERROR)
            return refusal
        }
        if (holderJob?.isActive == false) {
            val refusal = NetworkGateway.Admission.FailFast(FailureCode.Unexpected, reason = "holderCancelled")
            emitAdmission(egress, context, currentConfig, poolName(egress), refusal, DiagnosticSeverity.WARN)
            return refusal
        }
        if (egress.trafficClass == NetworkTrafficClass.AuthControl) {
            val decision = ledger.reserveControlPool(egress, context, currentConfig, holderJob) { leaseId -> recoverLeakedLease(leaseId) }
            val severity = if (decision is NetworkGateway.Admission.Grant) DiagnosticSeverity.INFO else DiagnosticSeverity.WARN
            emitAdmission(egress, context, currentConfig, POOL_CONTROL, decision, severity)
            return decision
        }
        val decision = admitDataPoolLocked(egress, context, currentConfig, nowMs, holderJob)
        refreshStatusLocked(nowMs)
        return decision
    }

    override suspend fun <T> withLease(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        onWait: (TaskWaitReason) -> Unit,
        onGranted: () -> Unit,
        block: suspend () -> T,
    ): NetworkGateway.LeaseOutcome<T> {
        val grant = waitQueue.awaitLease(egress, context, onWait, onGranted = {})
        return when (grant) {
            is NetworkGateway.LeaseOutcome.Refused -> {
                grant
            }

            is NetworkGateway.LeaseOutcome.Executed -> {
                NetworkGateway.LeaseOutcome.Executed(useGrantedLease(grant.value, onGranted) { block() })
            }
        }
    }

    override suspend fun <T> useGrantedLease(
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
                    release(lease)
                }
            }
        } finally {
            if (!released.get()) {
                released.set(true)
                release(lease)
            }
        }
    }

    override suspend fun awaitGrant(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        onWait: (TaskWaitReason) -> Unit,
        leaseHolderJob: Job?,
    ): NetworkGateway.LeaseOutcome<NetworkGateway.Lease> =
        waitQueue.awaitLease(
            egress = egress,
            context = context,
            onWait = onWait,
            onGranted = {},
            holderJobOverride = leaseHolderJob,
        )

    override suspend fun reevaluateWaiters() {
        mutex.withLock {
            syncClockAndFencesLocked()
            waitQueue.clearDeferredReadinessLocked()
            wakeNextWaitersLocked()
            refreshStatusLocked(monotonicClock.nowMs())
            availabilitySignalsMutable.tryEmit(Unit)
        }
    }

    override fun clearIceBreakScope(scopeKey: String) {
        connectivity.clearIceBreakScope(scopeKey)
    }

    override fun hasActiveAuthFreeze(): Boolean = cooldownAndFreeze.hasActiveFreeze()

    override fun isAuthFreezeBlocking(egress: NetworkEgress): Boolean = cooldownAndFreeze.isAuthFrozenFor(egress)

    internal fun wakeNextWaitersLocked() {
        waitQueue.wakeNextWaitersLocked()
    }

    override suspend fun release(lease: NetworkGateway.Lease) {
        withContext(NonCancellable) {
            mutex.withLock {
                val record = ledger.releaseLease(lease.id, disposeHandle = true)
                if (record != null) {
                    if (record.isZombie && record.trafficClass != NetworkTrafficClass.MediaProbe) {
                        channelGate.onZombieChanged(
                            host = record.host,
                            delta = -1,
                            crashed = false,
                            nowMs = monotonicClock.nowMs(),
                        )
                    }
                    refreshStatusLocked(monotonicClock.nowMs())
                    wakeNextWaitersLocked()
                    availabilitySignalsMutable.tryEmit(Unit)
                }
            }
        }
    }

    @Suppress("LongMethod")
    override suspend fun reportSignal(
        egress: NetworkEgress,
        signal: AdapterSignal,
        context: NetworkAttemptContext?,
    ) {
        var pendingProbe: PendingChannelProbe? = null
        var connectivityProbe: ConnectivityProbeStart? = null

        mutex.withLock {
            val nowMs = syncClockAndFencesLocked()
            val currentConfig = configState.value
            if (egress.trafficClass == NetworkTrafficClass.MediaProbe) {
                handleMediaProbeSignalLocked(egress, signal, context, nowMs)
            } else {
                val wasSuspended =
                    channelGate.readOnlyHealth(egress.host, nowMs).state == ChannelGate.HealthState.Suspended
                when (signal) {
                    AdapterSignal.Ok -> {
                        connectivity.pendingOfflineIceBreakConfirmation = false
                        channelGate.onOk(egress.host)
                        if (egress.host == GITHUB_API_HOST && !egress.credentialGroup.endsWith(ANON_SUFFIX)) {
                            anonymousDirectRestricted = false
                        }
                        pendingProbe = claimPiggybackProbeLocked(egress.host, nowMs, currentConfig)
                        availabilitySignalsMutable.tryEmit(Unit)
                    }

                    is AdapterSignal.SoftGlitch -> {
                        channelGate.onSoftGlitch(egress.host)
                        pendingProbe = claimPiggybackProbeLocked(egress.host, nowMs, currentConfig)
                    }

                    is AdapterSignal.HardFail -> {
                        channelGate.onHardFail(egress.host, nowMs, signal.isConnectivityError)
                        if (signal.isConnectivityError) {
                            connectivity.recordConnectivityFailure(egress.host, nowMs)?.let { claim ->
                                connectivityProbe =
                                    ConnectivityProbeStart(
                                        claim = claim,
                                        generation = networkGen,
                                        epoch = connectivity.currentEpoch(),
                                    )
                            }
                        }
                        pendingProbe = claimPiggybackProbeLocked(egress.host, nowMs, currentConfig)
                    }

                    is AdapterSignal.RateLimited -> {
                        cooldownAndFreeze.recordAdapterRateLimit(
                            egress = egress,
                            signal = signal,
                            context = context,
                            nowMs = nowMs,
                            connectivity = connectivity,
                            channelGate = channelGate,
                            affectsSharedHost = egress.trafficClass != NetworkTrafficClass.AuthControl,
                        )
                    }

                    is AdapterSignal.TargetTerminal -> {
                        channelGate.onTargetTerminal(egress.host)
                    }

                    is AdapterSignal.ZombieChanged -> {
                        channelGate.onZombieChanged(egress.host, signal.delta, signal.crashed, nowMs)
                        availabilitySignalsMutable.tryEmit(Unit)
                    }
                }
                reportChannelBanTrippedIfNew(egress.host, nowMs, wasSuspended)
                refreshStatusLocked(nowMs)
                wakeNextWaitersLocked()
            }
        }

        pendingProbe?.let { probe -> launchPiggybackProbe(probe) }
        connectivityProbe?.let { start -> runConnectivityJudgement(start) }
    }

    // MediaProbe traffic (Coil images, mirror latency probes) is fully isolated from shared host
    // health: only its own (host, credentialGroup) adapter cooldown may pause media requests.
    @Suppress("CyclomaticComplexMethod")
    private fun handleMediaProbeSignalLocked(
        egress: NetworkEgress,
        signal: AdapterSignal,
        context: NetworkAttemptContext?,
        nowMs: Long,
    ) {
        when (signal) {
            is AdapterSignal.RateLimited -> {
                cooldownAndFreeze.recordAdapterRateLimit(
                    egress = egress,
                    signal = signal,
                    context = context,
                    nowMs = nowMs,
                    connectivity = connectivity,
                    channelGate = channelGate,
                    affectsSharedHost = false,
                )
                refreshStatusLocked(nowMs)
                wakeNextWaitersLocked()
            }

            is AdapterSignal.HardFail -> {
                NetworkGatewayDiagnostics.reportFallback(
                    reporter = reporter,
                    fallbackKind = "MediaHardFailIsolated",
                    severity = DiagnosticSeverity.WARN,
                    outcome = "isolated",
                    host = egress.host,
                    detailCode = signal.reason,
                    operationId = context?.operationId,
                    parentOperationId = context?.parentOperationId,
                    stage = "network-signal",
                    extraData = mapOf("isConnectivityError" to signal.isConnectivityError.toString()),
                )
                refreshStatusLocked(nowMs)
            }

            AdapterSignal.Ok,
            is AdapterSignal.SoftGlitch,
            is AdapterSignal.TargetTerminal,
            is AdapterSignal.ZombieChanged,
            -> {
                refreshStatusLocked(nowMs)
            }
        }
    }

    override suspend fun acquireAuthFreeze(
        scope: AuthFreezeLease.Scope,
        timeoutMs: Long,
    ): AuthFreezeLease {
        val effectiveTimeout = timeoutMs.coerceAtLeast(1L)
        val record =
            mutex.withLock {
                val nowMs = syncClockAndFencesLocked()
                cooldownAndFreeze
                    .createFreeze(
                        scope = scope,
                        nowMs = nowMs,
                        timeoutMs = effectiveTimeout,
                        coroScope = this.scope,
                        activeControlCount = ledger.activeControlCount,
                        config = configState.value,
                        onTimeout = ::releaseFreezeByTimeout,
                    ).also { refreshStatusLocked(nowMs) }
            }
        return buildAuthFreezeLease(record)
    }

    override suspend fun onNetworkGenerationChanged() {
        notifyNetworkChanged("networkChanged")
    }

    override suspend fun notifyNetworkChanged(reason: String) {
        mutex.withLock {
            val nowMs = syncClockAndFencesLocked()
            advanceNetworkGenerationLocked()
            waitQueue.clearDeferredReadinessLocked()
            wakeNextWaitersLocked()
            refreshStatusLocked(nowMs)
            NetworkGatewayDiagnostics.reportFallback(
                reporter = reporter,
                fallbackKind = "NetworkGenerationAdvanced",
                severity = DiagnosticSeverity.INFO,
                outcome = "advanced",
                detailCode = reason,
                stage = "network-gateway",
                extraData =
                    mapOf(
                        "networkGeneration" to networkGen.toString(),
                        "proxyTypes" to ProxyManager.proxyTypeSummary(),
                    ),
            )
            availabilitySignalsMutable.tryEmit(Unit)
        }
    }

    override suspend fun notifyCredentialsChanged() {
        mutex.withLock {
            val nowMs = syncClockAndFencesLocked()
            if (!cooldownSource.githubCredentialGroup().endsWith(ANON_SUFFIX)) {
                anonymousDirectRestricted = false
            }
            waitQueue.clearDeferredReadinessLocked()
            wakeNextWaitersLocked()
            refreshStatusLocked(nowMs)
            availabilitySignalsMutable.tryEmit(Unit)
        }
    }

    override suspend fun resetSoftState() {
        mutex.withLock {
            val nowMs = syncClockAndFencesLocked()
            channelGate.resetSoftState()
            connectivity.resetSoftState()
            probeInFlight = false
            anonymousDirectRestricted = false
            cooldownAndFreeze.clearNonAccountCooldowns()
            NetworkGatewayDiagnostics.reportFallback(
                reporter = reporter,
                fallbackKind = "SoftStateReset",
                severity = DiagnosticSeverity.WARN,
                outcome = "reset",
                stage = "network-gateway",
            )
            waitQueue.clearDeferredReadinessLocked()
            wakeNextWaitersLocked()
            refreshStatusLocked(nowMs)
            availabilitySignalsMutable.tryEmit(Unit)
        }
    }

    private fun buildAuthFreezeLease(record: GatewayCooldownAndFreezeTracker.FreezeRecord): AuthFreezeLease =
        object : AuthFreezeLease {
            override val scope: AuthFreezeLease.Scope = record.scope
            override val isActive: Boolean get() = record.active

            override suspend fun release() {
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (cooldownAndFreeze.releaseFreeze(record.id, ledger.activeControlCount, configState.value)) {
                            refreshStatusLocked(monotonicClock.nowMs())
                            wakeNextWaitersLocked()
                            availabilitySignalsMutable.tryEmit(Unit)
                        }
                    }
                }
            }
        }

    @Suppress("ReturnCount")
    private fun admitDataPoolLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        currentConfig: NetworkGatewayConfig,
        nowMs: Long,
        holderJob: Job?,
    ): NetworkGateway.Admission {
        checkHardPreconditionsLocked(egress, context, currentConfig, nowMs)?.let { refusal ->
            emitAdmission(egress, context, currentConfig, POOL_DATA, refusal, DiagnosticSeverity.WARN)
            return refusal
        }

        val canBreakHost = connectivity.canIceBreak(context, egress.host)
        val gateRequest =
            ChannelGate.AdmitRequest(
                host = egress.host,
                baseCap = currentConfig.hostCap(egress.host),
                nowMs = nowMs,
                userInitiated = canBreakHost,
                demand = context.effectiveDemand(),
                source = egress.source,
            )
        val allow =
            when (val check = channelGate.previewAdmit(gateRequest)) {
                is ChannelGate.AdmitCheck.Allow -> {
                    check
                }

                else -> {
                    if (check is ChannelGate.AdmitCheck.Suspended) {
                        maybeLaunchSelfWakeProbeLocked(egress.host, nowMs)
                    }
                    val refusal = mapGateRefusal(check, context.hasNextHop)
                    val stateWire =
                        if (check is ChannelGate.AdmitCheck.Suspended) ChannelGate.HealthState.Suspended.wireName else null
                    emitAdmission(egress, context, currentConfig, POOL_DATA, refusal, DiagnosticSeverity.WARN, stateWire)
                    return refusal
                }
            }

        val cooldownCheck = checkCooldownDecisionLocked(egress, context, nowMs, canBreakHost)
        cooldownCheck.refusal?.let { decision ->
            emitAdmission(egress, context, currentConfig, POOL_DATA, decision, DiagnosticSeverity.WARN, allow.state.wireName)
            return decision
        }

        if (cooldownAndFreeze.isAuthFrozenFor(egress)) {
            val wait = NetworkGateway.Admission.WaitSignal(AUTH_FREEZE_BUCKET_ID, AUTH_FREEZE_BUCKET_ID)
            emitAdmission(egress, context, currentConfig, POOL_DATA, wait, DiagnosticSeverity.WARN, allow.state.wireName)
            return wait
        }

        val decision = reserveDataOrWaitLocked(egress, context, currentConfig, allow, nowMs, holderJob)
        if (decision is NetworkGateway.Admission.Grant) {
            channelGate.commitAdmit(gateRequest)
            if (allow.brokeIce) {
                channelGate.commitIceBreak(egress.host, nowMs)
                connectivity.markIceBreakUsed(context, egress.host)
            }
            if (connectivity.offlineSuspended && connectivity.canIceBreak(context, OFFLINE_ICE_BREAK_KEY)) {
                connectivity.consumeOfflineIceBreak(context, OFFLINE_ICE_BREAK_KEY)
            }
            if (cooldownCheck.bypassedSoftCooldown) {
                connectivity.markIceBreakUsed(context, egress.host)
            }
        }
        return decision
    }

    @Suppress("LongMethod")
    private fun reserveDataOrWaitLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        currentConfig: NetworkGatewayConfig,
        allow: ChannelGate.AdmitCheck.Allow,
        nowMs: Long,
        holderJob: Job?,
    ): NetworkGateway.Admission {
        val capacity =
            assessDataCapacityLocked(
                egress = egress,
                context = context,
                config = currentConfig,
                effectiveHostCap = allow.effectiveHostCap,
                nowMs = nowMs,
            )
        val blocked = capacity.blocked
        if (blocked != null) {
            val deferMs =
                ledger.peekRequestWindowDeferUntil(
                    windowKey = capacity.windowKey,
                    nowMs = nowMs,
                    requestsPerWindow = capacity.requestsPerWindow,
                    requestWindowMs = capacity.requestWindowMs,
                )
            val refusal =
                if (deferMs != null) {
                    NetworkGateway.Admission.DeferUntil(monotonicAtMs = deferMs, reason = "requestWindow")
                } else {
                    NetworkGateway.Admission.WaitSignal(blocked.wireName, "${blocked.wireName}:${blocked.active}/${blocked.cap}")
                }
            emitAdmission(
                egress,
                context,
                currentConfig,
                capacity.pool.wireName,
                refusal,
                DiagnosticSeverity.WARN,
                allow.state.wireName,
            )
            return refusal
        }
        val reservation =
            ledger.reserveDataBucketsAndWindow(
                GatewayBucketLedger.DataReserveRequest(
                    egress = egress,
                    pool = capacity.pool,
                    context = context,
                    windowKey = capacity.windowKey,
                    requestsPerWindow = capacity.requestsPerWindow,
                    requestWindowMs = capacity.requestWindowMs,
                    nowMs = nowMs,
                    holderJob = holderJob,
                    onLeak = { leaseId -> recoverLeakedLease(leaseId) },
                ),
            )
        val severity =
            if (reservation.admission is NetworkGateway.Admission.Grant) DiagnosticSeverity.INFO else DiagnosticSeverity.WARN
        emitAdmission(
            egress,
            context,
            currentConfig,
            capacity.pool.wireName,
            reservation.admission,
            severity,
            allow.state.wireName,
            rolledBack = reservation.rolledBack,
        )
        return reservation.admission
    }

    @Suppress("ReturnCount")
    private fun checkHardPreconditionsLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        currentConfig: NetworkGatewayConfig,
        nowMs: Long,
    ): NetworkGateway.Admission? {
        if (egress.host == GITHUB_API_HOST &&
            egress.credentialGroup.endsWith(ANON_SUFFIX) &&
            egress.source != NetworkSource.UpdateCheck
        ) {
            anonymousDirectRestricted = true
            return NetworkGateway.Admission.FailFast(FailureCode.AuthRequired, reason = "anonDirectRestricted")
        }
        if (connectivity.offlineSuspended && !connectivity.canIceBreak(context, OFFLINE_ICE_BREAK_KEY)) {
            maybeScheduleOfflineRejudgeLocked(nowMs)
            return NetworkGateway.Admission.FailFast(FailureCode.NetworkUnreachable, reason = "offlineSuspended")
        }
        if (channelGate.totalActiveZombies() >= currentConfig.globalMaxConcurrent) {
            return NetworkGateway.Admission.FailFast(FailureCode.ResourceStuck, reason = "poolSaturatedByZombies")
        }
        return null
    }

    @Suppress("ReturnCount")
    private fun maybeScheduleOfflineRejudgeLocked(
        nowMs: Long,
        ignoreInterval: Boolean = false,
    ) {
        if (offlineRejudgeInFlight) return
        val lastJudgementMs = connectivity.lastJudgementAtMs()
        if (!ignoreInterval && lastJudgementMs != null && nowMs - lastJudgementMs < offlineRejudgeIntervalMs) return
        if (scope == null) return
        offlineRejudgeJob?.cancel()
        offlineRejudgeJob = null
        offlineRejudgeInFlight = true
        val start =
            ConnectivityProbeStart(
                claim = null,
                generation = networkGen,
                epoch = connectivity.currentEpoch(),
            )
        scope.launch {
            try {
                runConnectivityJudgement(start)
            } finally {
                withContext(NonCancellable) {
                    mutex.withLock {
                        offlineRejudgeInFlight = false
                        refreshStatusLocked(monotonicClock.nowMs())
                    }
                }
            }
        }
    }

    @Suppress("ReturnCount", "UnusedParameter")
    private fun scheduleOfflineSelfWakeLocked(nowMs: Long) {
        val hasWaiters = waitQueue.pendingWaiterCount() > 0
        val hasSubscribers = availabilitySignalsMutable.subscriptionCount.value > 0
        if (!connectivity.offlineSuspended || (!hasWaiters && !hasSubscribers)) {
            offlineRejudgeJob?.cancel()
            offlineRejudgeJob = null
            return
        }
        if (offlineRejudgeInFlight || offlineRejudgeJob?.isActive == true) return
        val targetScope = scope ?: return
        offlineRejudgeJob =
            targetScope.launch {
                delayFn(offlineRejudgeIntervalMs)
                onOfflineSelfWakeTimer()
            }
    }

    private suspend fun onOfflineSelfWakeTimer() {
        withContext(NonCancellable) {
            mutex.withLock {
                offlineRejudgeJob = null
                val nowMs = syncClockAndFencesLocked()
                if (!connectivity.offlineSuspended || offlineRejudgeInFlight) {
                    refreshStatusLocked(nowMs)
                    return@withLock
                }
                val lastJudgementMs = connectivity.lastJudgementAtMs()
                if (lastJudgementMs != null && nowMs - lastJudgementMs < offlineRejudgeIntervalMs) {
                    refreshStatusLocked(nowMs)
                    return@withLock
                }
                offlineRejudgeIntervalMs = OFFLINE_REJUDGE_RETRY_INTERVAL_MS
                maybeScheduleOfflineRejudgeLocked(nowMs, ignoreInterval = true)
            }
        }
    }

    @Suppress("ReturnCount")
    private fun scheduleChannelAttentionLocked(nowMs: Long) {
        val targetScope = scope ?: return
        val earliest = channelGate.earliestAttentionAtMs(nowMs)
        if (earliest == null) {
            channelAttentionJob?.cancel()
            channelAttentionJob = null
            scheduledChannelAttentionAtMs = null
            stalledChannelAttentionAtMs = null
            return
        }
        val target =
            if (earliest <= nowMs && stalledChannelAttentionAtMs == earliest) {
                nowMs + CHANNEL_ATTENTION_STALL_RETRY_MS
            } else {
                earliest
            }
        val needsReschedule =
            channelAttentionJob?.isActive != true || scheduledChannelAttentionAtMs != target
        if (!needsReschedule) return
        channelAttentionJob?.cancel()
        scheduledChannelAttentionAtMs = target
        val waitMs = (target - nowMs).coerceAtLeast(1L)
        channelAttentionJob =
            targetScope.launch {
                delayFn(waitMs)
                onChannelAttentionTimer(target)
            }
    }

    private suspend fun onChannelAttentionTimer(targetMs: Long) {
        var probe: PendingChannelProbe? = null
        withContext(NonCancellable) {
            mutex.withLock {
                channelAttentionJob = null
                scheduledChannelAttentionAtMs = null
                val nowMs = syncClockAndFencesLocked()
                if (nowMs < targetMs) {
                    stalledChannelAttentionAtMs = targetMs
                    refreshStatusLocked(nowMs)
                    return@withLock
                }
                val trippedBefore = channelGate.trippedChannelCount(nowMs)
                refreshStatusLocked(nowMs, scheduleTimers = false)
                val trippedAfter = channelGate.trippedChannelCount(nowMs)
                var shouldEmit = trippedAfter < trippedBefore
                if (!probeInFlight) {
                    val candidate =
                        channelGate.nextBanPoolCandidate(
                            excludingHost = null,
                            nowMs = nowMs,
                            isCooldownBlocked = { host -> cooldownAndFreeze.isHostCooldownBlocked(host, nowMs) },
                            hostCapOf = { host -> configState.value.hostCap(host) },
                        )
                    if (candidate != null) {
                        stalledChannelAttentionAtMs = null
                        probe = startChannelProbeLocked(candidate)
                        shouldEmit = true
                    } else if (trippedAfter == 0) {
                        stalledChannelAttentionAtMs = null
                    } else {
                        val earliest = channelGate.earliestAttentionAtMs(nowMs)
                        stalledChannelAttentionAtMs = earliest?.takeIf { it <= nowMs }
                    }
                } else {
                    stalledChannelAttentionAtMs =
                        channelGate.earliestAttentionAtMs(nowMs)?.takeIf { it <= nowMs }
                }
                wakeNextWaitersLocked()
                if (shouldEmit) availabilitySignalsMutable.tryEmit(Unit)
                if (probe == null) {
                    refreshStatusLocked(nowMs)
                }
            }
        }
        probe?.let { launchPiggybackProbe(it) }
    }

    private fun mapGateRefusal(
        check: ChannelGate.AdmitCheck,
        hasNextHop: Boolean,
    ): NetworkGateway.Admission =
        when (check) {
            ChannelGate.AdmitCheck.SaturatedByZombies -> {
                if (hasNextHop) {
                    NetworkGateway.Admission.SwitchHop(FailureCode.ResourceStuck, reason = "hostSaturatedByZombies")
                } else {
                    NetworkGateway.Admission.FailFast(FailureCode.ResourceStuck, reason = "hostSaturatedByZombies")
                }
            }

            ChannelGate.AdmitCheck.Suspended -> {
                if (hasNextHop) {
                    NetworkGateway.Admission.SwitchHop(FailureCode.NetworkUnreachable, reason = "channelSuspended")
                } else {
                    NetworkGateway.Admission.FailFast(FailureCode.NetworkUnreachable, reason = "channelSuspended")
                }
            }

            ChannelGate.AdmitCheck.PrefetchBlocked -> {
                NetworkGateway.Admission.FailFast(FailureCode.NetworkUnreachable, reason = "prefetchBlockedInDegradedChannel")
            }

            is ChannelGate.AdmitCheck.Allow -> {
                error("unexpected allow in refusal mapper")
            }
        }

    private fun checkCooldownDecisionLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        nowMs: Long,
        canBreakSoftCooldown: Boolean,
    ): CooldownCheckResult {
        val cooldown = cooldownAndFreeze.effectiveCooldown(egress, nowMs) ?: return CooldownCheckResult()
        if (cooldown.newlyObservedClamp) {
            NetworkGatewayDiagnostics.reportFallback(
                reporter = reporter,
                fallbackKind = "RateLimitClamped",
                severity = DiagnosticSeverity.WARN,
                host = egress.host,
                detailCode = cooldown.clampReason,
                operationId = context.operationId,
                parentOperationId = context.parentOperationId,
                stage = "network-admission",
                extraData = mapOf("remainingMs" to cooldown.remainingMs.toString()),
            )
        }
        return when {
            canBreakSoftCooldown && !cooldown.isAccountScoped -> {
                CooldownCheckResult(bypassedSoftCooldown = true)
            }

            context.hasNextHop -> {
                CooldownCheckResult(
                    refusal = NetworkGateway.Admission.SwitchHop(FailureCode.CooldownActive, cooldown.remainingMs, reason = "cooldown"),
                )
            }

            cooldown.remainingMs <= SHORT_COOLDOWN_DEFER_THRESHOLD_MS -> {
                CooldownCheckResult(
                    refusal = NetworkGateway.Admission.DeferUntil(cooldown.untilMonotonicMs, reason = "shortCooldown"),
                )
            }

            else -> {
                CooldownCheckResult(
                    refusal =
                        NetworkGateway.Admission.FailFast(
                            FailureCode.CooldownActive,
                            cooldown.remainingMs,
                            reason = "longCooldown",
                        ),
                )
            }
        }
    }

    private fun syncClockAndFencesLocked(): Long {
        val nowMs = monotonicClock.nowMs()
        val currentSleepGen = monotonicClock.sleepWakeGeneration.value
        if (currentSleepGen != observedSleepWakeGen) {
            observedSleepWakeGen = currentSleepGen
            val deltaMs = monotonicClock.lastSleepCompensationDeltaMs()
            advanceNetworkGenerationLocked()
            wakeNextWaitersLocked()
            NetworkGatewayDiagnostics.reportFallback(
                reporter = reporter,
                fallbackKind = "SleepWakeCompensation",
                severity = DiagnosticSeverity.WARN,
                outcome = "compensated",
                stage = "monotonic-clock",
                extraData = mapOf("deltaMs" to deltaMs.toString(), "networkGeneration" to networkGen.toString()),
            )
            availabilitySignalsMutable.tryEmit(Unit)
        }
        if (cooldownAndFreeze.expireTimedOutFreezes(nowMs)) {
            wakeNextWaitersLocked()
            availabilitySignalsMutable.tryEmit(Unit)
        }
        return nowMs
    }

    private suspend fun releaseFreezeByTimeout(freezeId: Long) {
        withContext(NonCancellable) {
            mutex.withLock {
                if (cooldownAndFreeze.releaseFreezeByTimeout(freezeId)) {
                    refreshStatusLocked(monotonicClock.nowMs())
                    wakeNextWaitersLocked()
                    availabilitySignalsMutable.tryEmit(Unit)
                }
            }
        }
    }

    private fun advanceNetworkGenerationLocked() {
        networkGen += 1L
        probeInFlight = false
        connectivity.onNetworkGenerationChanged()
        channelGate.onNetworkGenerationChanged()
        cooldownAndFreeze.clearNonAccountCooldowns()
    }

    internal fun refreshStatusLocked(
        nowMs: Long,
        scheduleTimers: Boolean = true,
    ) {
        if (anonymousDirectRestricted && !cooldownSource.githubCredentialGroup().endsWith(ANON_SUFFIX)) {
            anonymousDirectRestricted = false
        }
        cooldownAndFreeze.pruneExpiredAdapterCooldowns(nowMs)
        val hasSoftState =
            channelGate.hasResettableSoftState(nowMs) ||
                connectivity.offlineSuspended ||
                cooldownAndFreeze.hasResettableCooldown(nowMs)
        statusTracker.refresh(
            isAuthFrozen = cooldownAndFreeze.hasActiveFreeze(),
            isAnonymousDirectRestricted = anonymousDirectRestricted,
            isOfflineSuspended = connectivity.offlineSuspended,
            activeCooldowns = cooldownAndFreeze.activeCooldownCount(nowMs),
            trippedChannelCount = channelGate.trippedChannelCount(nowMs),
            hasResettableSoftState = hasSoftState,
            networkGeneration = networkGen,
        )
        cooldownAndFreeze.scheduleExpiryRefresh(
            nowMs = nowMs,
            coroScope = scope,
            delayFn = delayFn,
            onExpired = ::onCooldownExpiryTimer,
        )
        if (scheduleTimers) {
            scheduleChannelAttentionLocked(nowMs)
            scheduleOfflineSelfWakeLocked(nowMs)
        }
    }

    private suspend fun onCooldownExpiryTimer(targetExpiryMs: Long) {
        withContext(NonCancellable) {
            mutex.withLock {
                val nowMs = syncClockAndFencesLocked()
                if (nowMs < targetExpiryMs) {
                    cooldownAndFreeze.markExpiryStalled(targetExpiryMs)
                } else {
                    cooldownAndFreeze.clearExpiryStall()
                    refreshStatusLocked(nowMs)
                    wakeNextWaitersLocked()
                    availabilitySignalsMutable.tryEmit(Unit)
                }
            }
        }
    }

    private fun claimPiggybackProbeLocked(
        currentHost: String,
        nowMs: Long,
        currentConfig: NetworkGatewayConfig,
    ): PendingChannelProbe? {
        val candidate =
            if (probeInFlight || scope == null) {
                null
            } else {
                channelGate.nextBanPoolCandidate(
                    excludingHost = currentHost,
                    nowMs = nowMs,
                    isCooldownBlocked = { host -> cooldownAndFreeze.isHostCooldownBlocked(host, nowMs) },
                    hostCapOf = { host -> currentConfig.hostCap(host) },
                )
            }
        return candidate?.let { host -> startChannelProbeLocked(host) }
    }

    @Suppress("ReturnCount")
    private fun maybeLaunchSelfWakeProbeLocked(
        host: String,
        nowMs: Long,
    ) {
        if (probeInFlight || scope == null) return
        val snapshot = channelGate.snapshot(host, nowMs)
        if (snapshot.state != ChannelGate.HealthState.Suspended) return
        val suspendedUntilMs = snapshot.suspendedUntilMs ?: return
        if (nowMs < suspendedUntilMs) return
        launchPiggybackProbe(startChannelProbeLocked(host))
    }

    internal fun reportChannelBanTripped(host: String) {
        NetworkGatewayDiagnostics.reportFallback(
            reporter = reporter,
            fallbackKind = "ChannelBanTripped",
            severity = DiagnosticSeverity.WARN,
            outcome = "banned",
            host = GatewayNetworkRunner.sanitizeDiagnosticHost(host),
            detailCode = "suspended",
            stage = "channel-gate",
            extraData = mapOf("networkGeneration" to networkGen.toString()),
        )
    }

    private fun reportChannelBanTrippedIfNew(
        host: String,
        nowMs: Long,
        wasSuspended: Boolean,
    ) {
        if (!wasSuspended && channelGate.readOnlyHealth(host, nowMs).state == ChannelGate.HealthState.Suspended) {
            reportChannelBanTripped(host)
        }
    }

    private fun reportChannelProbeSettled(
        host: String,
        succeeded: Boolean,
    ) {
        NetworkGatewayDiagnostics.reportFallback(
            reporter = reporter,
            fallbackKind = "ChannelProbeSettled",
            severity = if (succeeded) DiagnosticSeverity.INFO else DiagnosticSeverity.WARN,
            outcome = if (succeeded) "succeeded" else "failed",
            host = GatewayNetworkRunner.sanitizeDiagnosticHost(host),
            detailCode = if (succeeded) "success" else "failure",
            stage = "channel-probe",
            extraData = mapOf("networkGeneration" to networkGen.toString()),
        )
    }

    private fun reportConnectivityVerdictApplied(
        verdict: ConnectivityJudge.Verdict,
        wasOffline: Boolean,
        hostsInWindow: Set<String>,
    ) {
        val offline = verdict == ConnectivityJudge.Verdict.Offline
        if (!offline && wasOffline == connectivity.offlineSuspended) return
        NetworkGatewayDiagnostics.reportFallback(
            reporter = reporter,
            fallbackKind = "ConnectivityVerdictApplied",
            severity = if (offline) DiagnosticSeverity.WARN else DiagnosticSeverity.INFO,
            outcome = if (offline) "offline" else "online",
            detailCode = if (offline) "offline" else "online",
            stage = "connectivity-judge",
            extraData =
                mapOf(
                    "hostsInWindow" to hostsInWindow.size.toString(),
                    "networkGeneration" to networkGen.toString(),
                ),
        )
    }

    private fun startChannelProbeLocked(host: String): PendingChannelProbe {
        probeInFlight = true
        val attemptId = nextProbeAttemptId++
        probeAttemptId = attemptId
        return PendingChannelProbe(host = host, generation = networkGen, attemptId = attemptId)
    }

    private fun launchPiggybackProbe(probe: PendingChannelProbe) {
        val targetScope = scope ?: return
        targetScope.launch {
            val succeeded =
                try {
                    withTimeoutOrNull(ChannelGate.PROBE_TIMEOUT_MS) { channelProber.probe(probe.host) } == true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
            withContext(NonCancellable) {
                mutex.withLock {
                    val nowMs = monotonicClock.nowMs()
                    val currentAttempt = probeInFlight && probeAttemptId == probe.attemptId
                    if (currentAttempt) {
                        probeInFlight = false
                        if (networkGen == probe.generation) {
                            val wasSuspended =
                                channelGate.readOnlyHealth(probe.host, nowMs).state ==
                                    ChannelGate.HealthState.Suspended
                            channelGate.onProbeResult(host = probe.host, succeeded = succeeded, nowMs = nowMs)
                            reportChannelProbeSettled(probe.host, succeeded)
                            reportChannelBanTrippedIfNew(probe.host, nowMs, wasSuspended)
                            refreshStatusLocked(nowMs)
                            wakeNextWaitersLocked()
                            availabilitySignalsMutable.tryEmit(Unit)
                        }
                    }
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runConnectivityJudgement(start: ConnectivityProbeStart) {
        var applied = false
        try {
            val verdict =
                try {
                    withTimeoutOrNull(CONNECTIVITY_PROBE_TIMEOUT_MS) { connectivityJudge.judge() }
                        ?: ConnectivityJudge.Verdict.Online
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ConnectivityJudge.Verdict.Online
                }
            withContext(NonCancellable) {
                mutex.withLock {
                    val nowMs = monotonicClock.nowMs()
                    val hostsInWindow = start.claim?.hostsInWindow ?: emptySet()
                    if (networkGen == start.generation) {
                        val wasOffline = connectivity.offlineSuspended
                        applied =
                            connectivity.applyVerdict(
                                verdict = verdict,
                                hostsInWindow = hostsInWindow,
                                nowMs = nowMs,
                                channelGate = channelGate,
                                stamp =
                                    GatewayConnectivityTracker.ProbeStamp(
                                        epoch = start.epoch,
                                        token = start.claim?.token,
                                    ),
                            )
                        if (applied) {
                            if (!connectivity.offlineSuspended) {
                                offlineRejudgeIntervalMs = OFFLINE_REJUDGE_FIRST_INTERVAL_MS
                            }
                            refreshStatusLocked(nowMs)
                            wakeNextWaitersLocked()
                            reportConnectivityVerdictApplied(verdict, wasOffline, hostsInWindow)
                            availabilitySignalsMutable.tryEmit(Unit)
                        }
                    }
                }
            }
        } finally {
            val claim = start.claim
            if (!applied && claim != null) {
                withContext(NonCancellable) {
                    mutex.withLock { connectivity.abortProbe(claim) }
                }
            }
        }
    }

    private fun poolName(egress: NetworkEgress): String =
        if (egress.trafficClass == NetworkTrafficClass.AuthControl) POOL_CONTROL else POOL_DATA

    private fun emitAdmission(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        config: NetworkGatewayConfig,
        pool: String,
        admission: NetworkGateway.Admission,
        severity: DiagnosticSeverity,
        channelState: String? = null,
        rolledBack: Boolean = false,
    ) {
        if (
            egress.trafficClass == NetworkTrafficClass.MediaProbe &&
            admission is NetworkGateway.Admission.Grant &&
            !rolledBack
        ) {
            return
        }
        val active = if (pool == POOL_CONTROL) ledger.activeControlCount else ledger.activeGlobalCount()
        val cap = if (pool == POOL_CONTROL) config.controlPoolMaxConcurrent else config.globalMaxConcurrent
        NetworkGatewayDiagnostics.reportAdmission(
            reporter,
            egress,
            context,
            config,
            pool,
            active,
            cap,
            admission,
            severity,
            channelState,
            rolledBack,
        )
    }

    private data class CooldownCheckResult(
        val refusal: NetworkGateway.Admission? = null,
        val bypassedSoftCooldown: Boolean = false,
    )

    private data class PendingChannelProbe(
        val host: String,
        val generation: Long,
        val attemptId: Long,
    )

    private data class ConnectivityProbeStart(
        val claim: GatewayConnectivityTracker.ProbeClaim?,
        val generation: Long,
        val epoch: Long,
    )

    companion object {
        const val SHORT_COOLDOWN_DEFER_THRESHOLD_MS = 10_000L
        const val CONNECTIVITY_FAILURE_WINDOW_MS = 10_000L
        const val CONNECTIVITY_TRIGGER_COUNT = 3
        const val CONNECTIVITY_PROBE_COOLDOWN_MS = 30_000L
        const val CONNECTIVITY_PROBE_TIMEOUT_MS = 2_000L
        const val OFFLINE_REJUDGE_FIRST_INTERVAL_MS = 5_000L
        const val OFFLINE_REJUDGE_RETRY_INTERVAL_MS = 15_000L
        const val CHANNEL_ATTENTION_STALL_RETRY_MS = 5_000L
        const val AUTH_FREEZE_BUCKET_ID = "fence:authFreeze"
        const val MAX_MEDIA_QUEUE = GatewayWaitQueue.MAX_MEDIA_QUEUE
        const val AGING_THRESHOLD_MS = GatewayWaitQueue.AGING_THRESHOLD_MS
        const val BUSINESS_QUEUE_WAIT_TIMEOUT_MS = GatewayWaitQueue.BUSINESS_QUEUE_WAIT_TIMEOUT_MS
        const val MEDIA_QUEUE_WAIT_TIMEOUT_MS = GatewayWaitQueue.MEDIA_QUEUE_WAIT_TIMEOUT_MS
        const val ZOMBIE_LEASE_TIMEOUT_MS = 5_000L

        const val GITHUB_API_HOST = "api.github.com"
        const val ANON_SUFFIX = ":anon"
        private const val POOL_CONTROL = "control"
        private const val POOL_DATA = "data"
        const val OFFLINE_ICE_BREAK_KEY = "*"
        private const val SIGNAL_BUFFER_CAPACITY = 64
    }
}
