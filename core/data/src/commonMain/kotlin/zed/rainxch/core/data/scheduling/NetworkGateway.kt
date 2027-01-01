package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.scheduling.DynamicSourceProfile
import zed.rainxch.core.domain.scheduling.DynamicSourceRegistrationResult
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayStatusObserver
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.core.domain.scheduling.TaskWaitReason

// Narrow Gate 2 admission boundary. Every attempt gets an immediate 1-to-5 mechanical verdict
// without blocking on capacity; callers release local slots and wake via availabilitySignals.
@Suppress("TooManyFunctions")
interface NetworkGateway : GatewayStatusObserver {
    val config: NetworkGatewayConfig
    val maxGlobalConcurrent: Int get() = config.globalMaxConcurrent
    val availabilitySignals: SharedFlow<Unit>
    override val statusFlow: StateFlow<GatewayUiStatus>
    val networkGeneration: Long

    fun currentMonotonicMs(): Long = 0L

    // Null while no request had to wait for the next request window.
    fun requestWindowOpensAtMs(): Long? = null

    fun githubCredentialGroup(): String = "github-core:anon"

    fun forgejoCredentialGroup(host: String): String = "forgejo:${host.trim().lowercase()}:anon"

    suspend fun admit(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
    ): Admission

    suspend fun <T> withLease(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        onWait: (TaskWaitReason) -> Unit = {},
        onGranted: () -> Unit = {},
        block: suspend () -> T,
    ): LeaseOutcome<T> =
        when (val grant = awaitGrant(egress, context, onWait)) {
            is LeaseOutcome.Executed -> {
                LeaseOutcome.Executed(useGrantedLease(grant.value, onGranted) { block() })
            }

            is LeaseOutcome.Refused -> {
                grant
            }
        }

    suspend fun <T> useGrantedLease(
        lease: Lease,
        onGranted: () -> Unit = {},
        block: suspend () -> T,
    ): T {
        try {
            onGranted()
            return block()
        } finally {
            withContext(NonCancellable) {
                release(lease)
            }
        }
    }

    suspend fun awaitGrant(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        onWait: (TaskWaitReason) -> Unit = {},
        leaseHolderJob: Job? = null,
    ): LeaseOutcome<Lease> =
        when (val admission = admit(egress, context)) {
            is Admission.Grant -> LeaseOutcome.Executed(admission.lease)
            else -> LeaseOutcome.Refused(admission)
        }

    suspend fun release(lease: Lease)

    suspend fun reportSignal(
        egress: NetworkEgress,
        signal: AdapterSignal,
        context: NetworkAttemptContext? = null,
    )

    suspend fun acquireAuthFreeze(
        scope: AuthFreezeLease.Scope = AuthFreezeLease.Scope.GitHubApi,
        timeoutMs: Long = config.authFreezeDefaultTimeoutMs,
    ): AuthFreezeLease

    suspend fun onNetworkGenerationChanged()

    suspend fun notifyNetworkChanged(reason: String) {
        onNetworkGenerationChanged()
    }

    suspend fun notifyCredentialsChanged() {}

    suspend fun resetSoftState()

    suspend fun updateConfig(config: NetworkGatewayConfig): Boolean

    suspend fun reevaluateWaiters() {}

    fun clearIceBreakScope(scopeKey: String) {}

    fun hasActiveAuthFreeze(): Boolean = false

    fun isOfflineSuspended(): Boolean = false

    fun isSourceSuspended(sourceKey: String): Boolean = effectiveCapForSource(sourceKey, sourceKey) <= 0

    fun isAuthFreezeBlocking(egress: NetworkEgress): Boolean = false

    suspend fun registerDynamicSource(profile: DynamicSourceProfile): DynamicSourceRegistrationResult =
        DynamicSourceRegistrationResult.Rejected("unsupported")

    suspend fun unregisterDynamicSource(sourceId: String): Boolean = false

    fun dynamicSourceProfile(sourceKey: String): DynamicSourceProfile? = null

    fun activeCountForSource(sourceKey: String): Int = 0

    // Non-blocking snapshot check for background batch workers to yield before starting new items.
    fun hasActiveForegroundWork(): Boolean = false

    fun effectiveCapForSource(
        sourceKey: String,
        host: String = sourceKey,
    ): Int = config.hostCap(host)

    sealed interface Admission {
        data class Grant(
            val lease: Lease,
        ) : Admission

        data class FailFast(
            val code: FailureCode,
            val retryAfterMs: Long? = null,
            val reason: String = code.wireName,
        ) : Admission

        data class SwitchHop(
            val code: FailureCode,
            val retryAfterMs: Long? = null,
            val reason: String = code.wireName,
        ) : Admission

        data class DeferUntil(
            val monotonicAtMs: Long,
            val reason: String,
        ) : Admission

        data class WaitSignal(
            val bucketId: String,
            val reason: String = bucketId,
        ) : Admission
    }

    sealed interface LeaseOutcome<out T> {
        data class Executed<T>(
            val value: T,
        ) : LeaseOutcome<T>

        data class Refused(
            val admission: Admission,
        ) : LeaseOutcome<Nothing>
    }

    class Lease internal constructor(
        internal val id: Long,
    )
}

fun createInMemoryNetworkGateway(
    monotonicClock: MonotonicClock,
    githubCredentialGroup: String = "github-core:auth#1",
    initialConfig: NetworkGatewayConfig = NetworkGatewayConfig(),
): NetworkGateway =
    DefaultNetworkGateway(
        cooldownSource =
            object : EgressCooldownSource {
                override fun activeCooldownFor(
                    egress: NetworkEgress,
                    nowMonotonicMs: Long,
                ): ActiveCooldown? = null

                override fun githubCredentialGroup(): String = githubCredentialGroup
            },
        monotonicClock = monotonicClock,
        initialConfig = initialConfig,
    )
