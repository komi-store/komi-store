package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.scheduling.FailureCode

// Single admission boundary enforcing ControlPool/DataPool isolation, AuthFreezeLease fences,
// 3-state per-host health gates, dual-source cooldowns, strict 1-to-5 verdicts, and leak recovery.
@Suppress("TooManyFunctions", "LongParameterList", "TooGenericExceptionCaught", "LargeClass")
internal class DefaultNetworkGateway(
    private val cooldownSource: EgressCooldownSource,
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
    private val adapterCooldowns = mutableMapOf<CooldownKey, AdapterCooldown>()
    private val activeFreezes = mutableMapOf<Long, FreezeRecord>()

    private var nextFreezeId = 1L
    private var observedSleepWakeGen = monotonicClock.sleepWakeGeneration.value
    private var networkGen = 0L
    private var probeInFlight = false

    override val config: NetworkGatewayConfig get() = configState.value
    override val availabilitySignals: SharedFlow<Unit> = _availabilitySignals.asSharedFlow()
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
            admitDataPoolLocked(egress, context, currentConfig, nowMs, holderJob)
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
                    recordAdapterRateLimitLocked(egress, signal, context, nowMs)
                }

                is AdapterSignal.TargetTerminal -> {
                    channelGate.onTargetTerminal(egress.host)
                }

                is AdapterSignal.ZombieChanged -> {
                    channelGate.onZombieChanged(egress.host, signal.delta, signal.crashed, nowMs)
                    _availabilitySignals.tryEmit(Unit)
                }
            }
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
                val freezeId = nextFreezeId++
                FreezeRecord(freezeId, scope, nowMs + effectiveTimeout).also { created ->
                    activeFreezes[freezeId] = created
                    created.timeoutJob =
                        this.scope?.launch {
                            delay(effectiveTimeout)
                            releaseFreezeByTimeout(freezeId)
                        }
                    NetworkGatewayDiagnostics.reportAuthFreezeLifecycle(
                        reporter,
                        freezeId,
                        acquired = true,
                        ledger.activeControlCount,
                        configState.value,
                    )
                }
            }
        return buildAuthFreezeLease(record)
    }

    override suspend fun onNetworkGenerationChanged() {
        mutex.withLock {
            syncClockAndFencesLocked()
            advanceNetworkGenerationLocked()
            _availabilitySignals.tryEmit(Unit)
        }
    }

    override suspend fun resetSoftState() {
        mutex.withLock {
            syncClockAndFencesLocked()
            channelGate.resetSoftState()
            connectivity.resetSoftState()
            adapterCooldowns.entries.removeAll { !it.value.isAccountScoped }
            NetworkGatewayDiagnostics.reportFallback(
                reporter = reporter,
                fallbackKind = "SoftStateReset",
                severity = DiagnosticSeverity.WARN,
                outcome = "reset",
                stage = "network-gateway",
            )
            _availabilitySignals.tryEmit(Unit)
        }
    }

    private fun buildAuthFreezeLease(record: FreezeRecord): AuthFreezeLease =
        object : AuthFreezeLease {
            override val scope: AuthFreezeLease.Scope = record.scope
            override val isActive: Boolean get() = record.active

            override suspend fun release() {
                withContext(NonCancellable) {
                    mutex.withLock {
                        val removed = activeFreezes.remove(record.id) ?: return@withLock
                        removed.active = false
                        removed.timeoutJob?.cancel()
                        NetworkGatewayDiagnostics.reportAuthFreezeLifecycle(
                            reporter,
                            removed.id,
                            acquired = false,
                            ledger.activeControlCount,
                            configState.value,
                        )
                        _availabilitySignals.tryEmit(Unit)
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

        if (isAuthFrozenForLocked(egress)) {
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
        val buckets = ledger.applicableDataBuckets(egress, currentConfig, allow.effectiveHostCap, context.demand)
        val blocked = ledger.findBlockedBucket(buckets, egress.host, channelGate)
        if (blocked != null) {
            val deferMs = ledger.peekRequestWindowDeferUntil(egress.credentialGroup, nowMs, currentConfig)
            val refusal =
                if (deferMs != null) {
                    NetworkGateway.Admission.DeferUntil(monotonicAtMs = deferMs, reason = "requestWindow")
                } else {
                    NetworkGateway.Admission.WaitSignal(blocked.wireName, "${blocked.wireName}:${blocked.active}/${blocked.cap}")
                }
            emitAdmission(egress, context, currentConfig, POOL_DATA, refusal, DiagnosticSeverity.WARN, allow.state.wireName)
            return refusal
        }
        val reservation =
            ledger.reserveDataBucketsAndWindow(
                GatewayBucketLedger.DataReserveRequest(
                    egress = egress,
                    context = context,
                    config = currentConfig,
                    buckets = buckets,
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
            POOL_DATA,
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
        val cooldown = effectiveCooldownLocked(egress, nowMs) ?: return CooldownCheckResult()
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
        expireTimedOutFreezesLocked(nowMs)
        return nowMs
    }

    private fun expireTimedOutFreezesLocked(nowMs: Long) {
        val expiredIds = activeFreezes.values.filter { nowMs >= it.expiresAtMonotonicMs }.map { it.id }
        for (id in expiredIds) {
            val removed = activeFreezes.remove(id) ?: continue
            removed.active = false
            removed.timeoutJob?.cancel()
            NetworkGatewayDiagnostics.reportFallback(
                reporter = reporter,
                fallbackKind = "AuthFreezeTimeoutReleased",
                severity = DiagnosticSeverity.WARN,
                outcome = "released",
                host = GITHUB_API_HOST,
                detailCode = removed.scope.name,
                stage = "auth-freeze",
            )
            _availabilitySignals.tryEmit(Unit)
        }
    }

    private suspend fun releaseFreezeByTimeout(freezeId: Long) {
        withContext(NonCancellable) {
            mutex.withLock {
                val removed = activeFreezes.remove(freezeId) ?: return@withLock
                removed.active = false
                NetworkGatewayDiagnostics.reportFallback(
                    reporter = reporter,
                    fallbackKind = "AuthFreezeTimeoutReleased",
                    severity = DiagnosticSeverity.WARN,
                    outcome = "released",
                    host = GITHUB_API_HOST,
                    detailCode = removed.scope.name,
                    stage = "auth-freeze",
                )
                _availabilitySignals.tryEmit(Unit)
            }
        }
    }

    private fun advanceNetworkGenerationLocked() {
        networkGen += 1L
        connectivity.onNetworkGenerationChanged()
        channelGate.onNetworkGenerationChanged()
        adapterCooldowns.entries.removeAll { !it.value.isAccountScoped }
    }

    private fun isAuthFrozenForLocked(egress: NetworkEgress): Boolean =
        egress.host == GITHUB_API_HOST &&
            egress.trafficClass != NetworkTrafficClass.BulkTransfer &&
            egress.trafficClass != NetworkTrafficClass.AuthControl &&
            activeFreezes.values.any { it.active && it.scope == AuthFreezeLease.Scope.GitHubApi }

    private fun effectiveCooldownLocked(
        egress: NetworkEgress,
        nowMs: Long,
    ): ActiveCooldown? {
        val sourceCooldown = cooldownSource.activeCooldownFor(egress, nowMs)
        val key = CooldownKey(egress.host, egress.credentialGroup)
        val adapterEntry = adapterCooldowns[key]
        val adapterCooldown =
            if (adapterEntry != null && nowMs < adapterEntry.untilMonotonicMs) {
                ActiveCooldown(
                    adapterEntry.untilMonotonicMs,
                    adapterEntry.untilMonotonicMs - nowMs,
                    adapterEntry.isAccountScoped,
                    false,
                    null,
                    false,
                )
            } else {
                if (adapterEntry != null) {
                    adapterCooldowns.remove(key)
                    channelGate.onRateLimited(egress.host)
                }
                null
            }
        return listOfNotNull(sourceCooldown, adapterCooldown).maxByOrNull { it.untilMonotonicMs }
    }

    private fun recordAdapterRateLimitLocked(
        egress: NetworkEgress,
        signal: AdapterSignal.RateLimited,
        context: NetworkAttemptContext?,
        nowMs: Long,
    ) {
        val maxCap =
            if (egress.host == GITHUB_API_HOST) {
                RateLimitDurationResolver.GITHUB_MAX_COOLDOWN_MS
            } else {
                RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS
            }
        val resolved =
            RateLimitDurationResolver.resolve(
                retryAfterHeader = signal.retryAfterHeader,
                retryAfterSeconds = signal.retryAfterSeconds,
                resetEpochSeconds = signal.resetEpochSeconds,
                httpDateHeader = signal.httpDateHeader,
                localWallNowMs = monotonicClock.wallNowMs(),
                maxCooldownMs = maxCap,
            )
        if (resolved.wasClamped) {
            NetworkGatewayDiagnostics.reportFallback(
                reporter = reporter,
                fallbackKind = "RateLimitClamped",
                severity = DiagnosticSeverity.WARN,
                host = egress.host,
                detailCode = resolved.clampReason,
                operationId = context?.operationId,
                parentOperationId = context?.parentOperationId,
                stage = "network-signal",
                extraData = mapOf("effectiveMs" to resolved.durationMs.toString()),
            )
        }
        adapterCooldowns[CooldownKey(egress.host, egress.credentialGroup)] =
            AdapterCooldown(nowMs + resolved.durationMs, egress.credentialGroup.contains(AUTH_MARKER))
        connectivity.markRateLimitedHost(egress.host)
        channelGate.onRateLimited(egress.host)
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
                    isCooldownBlocked = { host ->
                        adapterCooldowns.entries.any { (k, v) -> k.host == host && nowMs < v.untilMonotonicMs }
                    },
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
                    channelGate.onProbeResult(host = host, succeeded = succeeded, nowMs = monotonicClock.nowMs())
                    probeInFlight = false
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
                connectivity.applyVerdict(verdict, hostsInWindow, monotonicClock.nowMs(), channelGate)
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

    private data class CooldownKey(
        val host: String,
        val credentialGroup: String,
    )

    private data class AdapterCooldown(
        val untilMonotonicMs: Long,
        val isAccountScoped: Boolean,
    )

    private data class CooldownCheckResult(
        val refusal: NetworkGateway.Admission? = null,
        val bypassedSoftCooldown: Boolean = false,
    )

    private class FreezeRecord(
        val id: Long,
        val scope: AuthFreezeLease.Scope,
        val expiresAtMonotonicMs: Long,
        var active: Boolean = true,
        var timeoutJob: Job? = null,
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
        private const val AUTH_MARKER = ":auth#"
        private const val POOL_CONTROL = "control"
        private const val POOL_DATA = "data"
        private const val OFFLINE_ICE_BREAK_KEY = "*"
        private const val SIGNAL_BUFFER_CAPACITY = 64
    }
}
