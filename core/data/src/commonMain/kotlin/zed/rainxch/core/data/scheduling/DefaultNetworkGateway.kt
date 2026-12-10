package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.scheduling.DynamicSourceProfile
import zed.rainxch.core.domain.scheduling.DynamicSourceRegistrationResult
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayUiStatus

// Single admission boundary enforcing ControlPool + 4-pool elastic DataPool bulkheads, AuthFreeze,
// 3-state per-host health gates, per-source caps, JS dynamic sources, and leak recovery.
@Suppress("TooManyFunctions", "LongParameterList", "TooGenericExceptionCaught", "LargeClass")
internal class DefaultNetworkGateway(
    cooldownSource: EgressCooldownSource,
    private val monotonicClock: MonotonicClock,
    private val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
    private val scope: CoroutineScope? = null,
    private val channelProber: ChannelGate.Prober = ChannelGate.Prober { false },
    private val connectivityJudge: ConnectivityJudge = ConnectivityJudge { ConnectivityJudge.Verdict.Online },
    initialConfig: NetworkGatewayConfig = NetworkGatewayConfig(),
) : NetworkGateway {
    private val mutex = Mutex()
    private val configState = MutableStateFlow(initialConfig.validated() ?: NetworkGatewayConfig())
    private val _availabilitySignals =
        MutableSharedFlow<Unit>(
            extraBufferCapacity = SIGNAL_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    private val ledger = GatewayBucketLedger()
    private val channelGate = ChannelGate()
    private val connectivity = GatewayConnectivityTracker()
    private val dynamicRegistry = DynamicSourceRegistry()
    private val statusTracker = GatewayStatusTracker()
    private val cooldownAndFreeze = GatewayCooldownAndFreezeTracker(cooldownSource, monotonicClock, reporter)

    private var observedSleepWakeGen = monotonicClock.sleepWakeGeneration.value
    private var networkGen = 0L
    private var probeInFlight = false
    private var anonymousDirectRestricted = false

    override val config: NetworkGatewayConfig get() = configState.value
    override val availabilitySignals: SharedFlow<Unit> = _availabilitySignals.asSharedFlow()
    override val statusFlow: StateFlow<GatewayUiStatus> = statusTracker.statusFlow
    override val networkGeneration: Long get() = networkGen

    internal suspend fun channelSnapshot(host: String): ChannelGate.Snapshot =
        mutex.withLock {
            val nowMs = syncClockAndFencesLocked()
            channelGate.snapshot(host, nowMs)
        }

    internal suspend fun isOfflineSuspended(): Boolean =
        mutex.withLock {
            syncClockAndFencesLocked()
            connectivity.offlineSuspended
        }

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
            _availabilitySignals.tryEmit(Unit)
            true
        }

    override suspend fun registerDynamicSource(profile: DynamicSourceProfile): DynamicSourceRegistrationResult =
        mutex.withLock {
            val result = dynamicRegistry.register(profile, reporter)
            if (result is DynamicSourceRegistrationResult.Registered) {
                _availabilitySignals.tryEmit(Unit)
            }
            result
        }

    override suspend fun unregisterDynamicSource(sourceId: String): Boolean =
        mutex.withLock {
            dynamicRegistry.unregister(sourceId)
        }

    override fun dynamicSourceProfile(sourceKey: String): DynamicSourceProfile? = dynamicRegistry.profileForSourceKey(sourceKey)

    override fun activeCountForSource(sourceKey: String): Int = ledger.activeCountForSource(sourceKey)

    override fun effectiveCapForSource(
        sourceKey: String,
        host: String,
    ): Int {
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

    @Suppress("ReturnCount")
    override suspend fun admit(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
    ): NetworkGateway.Admission {
        val holderJob = currentCoroutineContext()[Job]
        return mutex.withLock {
            val nowMs = syncClockAndFencesLocked()
            val currentConfig = configState.value
            if (!context.isComplete) {
                val refusal = NetworkGateway.Admission.FailFast(FailureCode.Unexpected, reason = "missingContext")
                emitAdmission(egress, context, currentConfig, poolName(egress), refusal, DiagnosticSeverity.ERROR)
                return@withLock refusal
            }
            if (egress.trafficClass == NetworkTrafficClass.AuthControl) {
                val decision = ledger.reserveControlPool(egress, context, currentConfig, holderJob, ::recoverLeakedLease)
                val severity = if (decision is NetworkGateway.Admission.Grant) DiagnosticSeverity.INFO else DiagnosticSeverity.WARN
                emitAdmission(egress, context, currentConfig, POOL_CONTROL, decision, severity)
                return@withLock decision
            }
            val decision = admitDataPoolLocked(egress, context, currentConfig, nowMs, holderJob)
            refreshStatusLocked(nowMs)
            decision
        }
    }

    override suspend fun release(lease: NetworkGateway.Lease) {
        withContext(NonCancellable) {
            mutex.withLock {
                if (ledger.releaseLease(lease.id, disposeHandle = true) != null) {
                    _availabilitySignals.tryEmit(Unit)
                }
            }
        }
    }

    override suspend fun reportSignal(
        egress: NetworkEgress,
        signal: AdapterSignal,
        context: NetworkAttemptContext?,
    ) {
        var probeHost: String? = null
        var connectivityWindowHosts: Set<String>? = null

        mutex.withLock {
            val nowMs = syncClockAndFencesLocked()
            val currentConfig = configState.value
            when (signal) {
                AdapterSignal.Ok -> {
                    channelGate.onOk(egress.host)
                    if (egress.host == GITHUB_API_HOST && !egress.credentialGroup.endsWith(ANON_SUFFIX)) {
                        anonymousDirectRestricted = false
                    }
                    probeHost = claimPiggybackProbeLocked(egress.host, nowMs, currentConfig)
                    _availabilitySignals.tryEmit(Unit)
                }

                is AdapterSignal.SoftGlitch -> {
                    channelGate.onSoftGlitch(egress.host)
                    probeHost = claimPiggybackProbeLocked(egress.host, nowMs, currentConfig)
                }

                is AdapterSignal.HardFail -> {
                    channelGate.onHardFail(egress.host, nowMs, signal.isConnectivityError)
                    if (signal.isConnectivityError) {
                        connectivityWindowHosts = connectivity.recordConnectivityFailure(egress.host, nowMs)
                    }
                    probeHost = claimPiggybackProbeLocked(egress.host, nowMs, currentConfig)
                }

                is AdapterSignal.RateLimited -> {
                    cooldownAndFreeze.recordAdapterRateLimit(egress, signal, context, nowMs, connectivity, channelGate)
                }

                is AdapterSignal.TargetTerminal -> {
                    channelGate.onTargetTerminal(egress.host)
                }

                is AdapterSignal.ZombieChanged -> {
                    channelGate.onZombieChanged(egress.host, signal.delta, signal.crashed, nowMs)
                    _availabilitySignals.tryEmit(Unit)
                }
            }
            refreshStatusLocked(nowMs)
        }

        probeHost?.let { host -> launchPiggybackProbe(host) }
        connectivityWindowHosts?.let { hosts -> runConnectivityJudgement(hosts) }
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
            refreshStatusLocked(nowMs)
            _availabilitySignals.tryEmit(Unit)
        }
    }

    override suspend fun resetSoftState() {
        mutex.withLock {
            val nowMs = syncClockAndFencesLocked()
            channelGate.resetSoftState()
            connectivity.resetSoftState()
            anonymousDirectRestricted = false
            cooldownAndFreeze.clearNonAccountCooldowns()
            NetworkGatewayDiagnostics.reportFallback(
                reporter = reporter,
                fallbackKind = "SoftStateReset",
                severity = DiagnosticSeverity.WARN,
                outcome = "reset",
                stage = "network-gateway",
            )
            refreshStatusLocked(nowMs)
            _availabilitySignals.tryEmit(Unit)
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
                            _availabilitySignals.tryEmit(Unit)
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
        checkHardPreconditionsLocked(egress, context, currentConfig)?.let { refusal ->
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
                demand = context.demand,
                source = egress.source,
            )
        val allow =
            when (val check = channelGate.checkAdmit(gateRequest)) {
                is ChannelGate.AdmitCheck.Allow -> {
                    if (check.brokeIce) connectivity.markIceBreakUsed(context, egress.host)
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
        if (decision is NetworkGateway.Admission.Grant && cooldownCheck.bypassedSoftCooldown) {
            connectivity.markIceBreakUsed(context, egress.host)
        }
        return decision
    }

    private fun reserveDataOrWaitLocked(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        currentConfig: NetworkGatewayConfig,
        allow: ChannelGate.AdmitCheck.Allow,
        nowMs: Long,
        holderJob: Job?,
    ): NetworkGateway.Admission {
        val pool = GatewayPoolLedger.resolvePool(egress.trafficClass, context.demand)
        val dynamicProfile = dynamicRegistry.profileForSourceKey(egress.sourceKey)
        val declaredSourceCap = dynamicProfile?.maxConcurrent ?: currentConfig.sourceKeyCap(egress.sourceKey)
        val effectiveSourceCap = minOf(declaredSourceCap, allow.effectiveHostCap)
        val windowKey = dynamicProfile?.sourceKey ?: egress.credentialGroup
        val requestsPerWindow = dynamicProfile?.requestsPerWindow ?: currentConfig.requestsPerWindow
        val requestWindowMs = dynamicProfile?.requestWindowMs ?: currentConfig.requestWindowMs

        val blocked =
            ledger.checkDataCapacity(
                egress = egress,
                pool = pool,
                config = currentConfig,
                effectiveHostCap = allow.effectiveHostCap,
                effectiveSourceCap = effectiveSourceCap,
                channelGate = channelGate,
            )
        if (blocked != null) {
            val deferMs = ledger.peekRequestWindowDeferUntil(windowKey, nowMs, requestsPerWindow, requestWindowMs)
            val refusal =
                if (deferMs != null) {
                    NetworkGateway.Admission.DeferUntil(monotonicAtMs = deferMs, reason = "requestWindow")
                } else {
                    NetworkGateway.Admission.WaitSignal(blocked.wireName, "${blocked.wireName}:${blocked.active}/${blocked.cap}")
                }
            emitAdmission(egress, context, currentConfig, pool.wireName, refusal, DiagnosticSeverity.WARN, allow.state.wireName)
            return refusal
        }
        val reservation =
            ledger.reserveDataBucketsAndWindow(
                GatewayBucketLedger.DataReserveRequest(
                    egress = egress,
                    pool = pool,
                    context = context,
                    windowKey = windowKey,
                    requestsPerWindow = requestsPerWindow,
                    requestWindowMs = requestWindowMs,
                    nowMs = nowMs,
                    holderJob = holderJob,
                    onLeak = ::recoverLeakedLease,
                ),
            )
        val severity =
            if (reservation.admission is NetworkGateway.Admission.Grant) DiagnosticSeverity.INFO else DiagnosticSeverity.WARN
        emitAdmission(
            egress,
            context,
            currentConfig,
            pool.wireName,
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
    ): NetworkGateway.Admission? {
        if (egress.host == GITHUB_API_HOST &&
            egress.credentialGroup.endsWith(ANON_SUFFIX) &&
            egress.source != NetworkSource.UpdateCheck
        ) {
            anonymousDirectRestricted = true
            return NetworkGateway.Admission.FailFast(FailureCode.AuthRequired, reason = "anonDirectRestricted")
        }
        if (connectivity.offlineSuspended) {
            if (connectivity.canIceBreak(context, OFFLINE_ICE_BREAK_KEY)) {
                connectivity.offlineSuspended = false
                connectivity.markIceBreakUsed(context, OFFLINE_ICE_BREAK_KEY)
            } else {
                return NetworkGateway.Admission.FailFast(FailureCode.NetworkUnreachable, reason = "offlineSuspended")
            }
        }
        if (channelGate.totalActiveZombies() >= currentConfig.globalMaxConcurrent) {
            return NetworkGateway.Admission.FailFast(FailureCode.ResourceStuck, reason = "poolSaturatedByZombies")
        }
        return null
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
        val cooldown = cooldownAndFreeze.effectiveCooldown(egress, nowMs, channelGate) ?: return CooldownCheckResult()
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

    private fun recoverLeakedLease(leaseId: Long) {
        if (mutex.tryLock()) {
            try {
                recoverLeakedLeaseLocked(leaseId)
            } finally {
                mutex.unlock()
            }
            return
        }
        scope?.launch {
            withContext(NonCancellable) {
                mutex.withLock { recoverLeakedLeaseLocked(leaseId) }
            }
        }
    }

    private fun recoverLeakedLeaseLocked(leaseId: Long) {
        val record = ledger.releaseLease(leaseId, disposeHandle = false) ?: return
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
        _availabilitySignals.tryEmit(Unit)
    }

    private fun syncClockAndFencesLocked(): Long {
        val nowMs = monotonicClock.nowMs()
        val currentSleepGen = monotonicClock.sleepWakeGeneration.value
        if (currentSleepGen != observedSleepWakeGen) {
            observedSleepWakeGen = currentSleepGen
            val deltaMs = monotonicClock.lastSleepCompensationDeltaMs()
            advanceNetworkGenerationLocked()
            NetworkGatewayDiagnostics.reportFallback(
                reporter = reporter,
                fallbackKind = "SleepWakeCompensation",
                severity = DiagnosticSeverity.WARN,
                outcome = "compensated",
                stage = "monotonic-clock",
                extraData = mapOf("deltaMs" to deltaMs.toString(), "networkGeneration" to networkGen.toString()),
            )
            _availabilitySignals.tryEmit(Unit)
        }
        if (cooldownAndFreeze.expireTimedOutFreezes(nowMs)) {
            _availabilitySignals.tryEmit(Unit)
        }
        return nowMs
    }

    private suspend fun releaseFreezeByTimeout(freezeId: Long) {
        withContext(NonCancellable) {
            mutex.withLock {
                if (cooldownAndFreeze.releaseFreezeByTimeout(freezeId)) {
                    refreshStatusLocked(monotonicClock.nowMs())
                    _availabilitySignals.tryEmit(Unit)
                }
            }
        }
    }

    private fun advanceNetworkGenerationLocked() {
        networkGen += 1L
        connectivity.onNetworkGenerationChanged()
        channelGate.onNetworkGenerationChanged()
        cooldownAndFreeze.clearNonAccountCooldowns()
    }

    private fun refreshStatusLocked(nowMs: Long) {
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
    }

    private fun claimPiggybackProbeLocked(
        currentHost: String,
        nowMs: Long,
        currentConfig: NetworkGatewayConfig,
    ): String? {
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
        if (candidate != null) probeInFlight = true
        return candidate
    }

    private fun launchPiggybackProbe(host: String) {
        val targetScope = scope ?: return
        targetScope.launch {
            val succeeded =
                try {
                    withTimeoutOrNull(ChannelGate.PROBE_TIMEOUT_MS) { channelProber.probe(host) } == true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
            withContext(NonCancellable) {
                mutex.withLock {
                    val nowMs = monotonicClock.nowMs()
                    channelGate.onProbeResult(host = host, succeeded = succeeded, nowMs = nowMs)
                    probeInFlight = false
                    refreshStatusLocked(nowMs)
                    _availabilitySignals.tryEmit(Unit)
                }
            }
        }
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
        probeInFlight = true
        launchPiggybackProbe(host)
    }

    private suspend fun runConnectivityJudgement(hostsInWindow: Set<String>) {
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
                connectivity.applyVerdict(verdict, hostsInWindow, nowMs, channelGate)
                refreshStatusLocked(nowMs)
                _availabilitySignals.tryEmit(Unit)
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

    companion object {
        const val SHORT_COOLDOWN_DEFER_THRESHOLD_MS = 10_000L
        const val CONNECTIVITY_FAILURE_WINDOW_MS = 10_000L
        const val CONNECTIVITY_TRIGGER_COUNT = 3
        const val CONNECTIVITY_PROBE_COOLDOWN_MS = 30_000L
        const val CONNECTIVITY_PROBE_TIMEOUT_MS = 2_000L
        const val AUTH_FREEZE_BUCKET_ID = "fence:authFreeze"

        private const val GITHUB_API_HOST = "api.github.com"
        private const val ANON_SUFFIX = ":anon"
        private const val POOL_CONTROL = "control"
        private const val POOL_DATA = "data"
        private const val OFFLINE_ICE_BREAK_KEY = "*"
        private const val SIGNAL_BUFFER_CAPACITY = 64
    }
}
