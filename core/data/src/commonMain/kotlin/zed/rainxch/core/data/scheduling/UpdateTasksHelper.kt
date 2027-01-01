package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskHandle
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.TaskStage
import zed.rainxch.core.domain.scheduling.UpdateSummary

internal object UpdateTasksHelper {
    fun resolveDynamicInFlightCap(
        configuredCap: Int,
        gateway: NetworkGateway?,
    ): Int {
        val gatewayCap = gateway?.maxGlobalConcurrent ?: configuredCap
        return maxOf(configuredCap, gatewayCap).coerceIn(1, NetworkGatewayConfig.MAX_GLOBAL_CONCURRENCY_CAP)
    }

    fun resolveSourceEffectiveCap(
        sourceKey: String,
        gateway: NetworkGateway?,
    ): Int {
        if (gateway == null) return Int.MAX_VALUE
        return if (sourceKey == DEFAULT_GITHUB_CHANNEL) {
            maxOf(
                gateway.effectiveCapForSource(UpdateEgress.BACKEND_HOST, UpdateEgress.BACKEND_HOST),
                gateway.effectiveCapForSource(UpdateEgress.GITHUB_HOST, UpdateEgress.GITHUB_HOST),
            )
        } else {
            gateway.effectiveCapForSource(sourceKey, sourceKey)
        }
    }

    fun isSourceSuspended(
        sourceKey: String,
        gateway: NetworkGateway?,
    ): Boolean {
        if (gateway == null) return false
        return if (sourceKey == DEFAULT_GITHUB_CHANNEL) {
            gateway.isSourceSuspended(UpdateEgress.GITHUB_HOST) &&
                gateway.isSourceSuspended(UpdateEgress.BACKEND_HOST)
        } else {
            gateway.isSourceSuspended(sourceKey)
        }
    }

    fun upToDateOutcome(): TaskOutcome.Completed<UpdateCheckResult> =
        TaskOutcome.Completed(UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE))

    fun immediateFailedHandle(failure: TaskFailure): TaskHandle<UpdateSummary> =
        object : TaskHandle<UpdateSummary> {
            override val stage: StateFlow<TaskStage> = MutableStateFlow(TaskStage.Terminal).asStateFlow()

            override suspend fun await(): TaskOutcome<UpdateSummary> {
                currentCoroutineContext().ensureActive()
                return TaskOutcome.Failed(failure)
            }

            override fun detachWait() = Unit
        }

    data class CooldownPolicy(
        val manualCooldownMs: Long,
        val autoFailureBackoffMs: Long,
    )

    data class CooldownUpdate(
        val manualCooldownUntilMs: Long?,
        val autoFailureBackoffUntilMs: Long?,
    )

    fun computeCheckAllCooldown(
        result: TaskOutcome<UpdateSummary>,
        terminalNow: Long,
        policy: CooldownPolicy,
        previous: CooldownUpdate,
    ): CooldownUpdate =
        when (result) {
            is TaskOutcome.Completed -> {
                val allFailed = result.value.total > 0 && result.value.completed == 0
                CooldownUpdate(
                    manualCooldownUntilMs = terminalNow + policy.manualCooldownMs,
                    autoFailureBackoffUntilMs = if (allFailed) terminalNow + policy.autoFailureBackoffMs else null,
                )
            }

            is TaskOutcome.Failed -> {
                val nextAuto =
                    if (result.error.code != FailureCode.CooldownActive) {
                        terminalNow + policy.autoFailureBackoffMs
                    } else {
                        previous.autoFailureBackoffUntilMs
                    }
                CooldownUpdate(
                    manualCooldownUntilMs = terminalNow + policy.manualCooldownMs,
                    autoFailureBackoffUntilMs = nextAuto,
                )
            }

            TaskOutcome.Cancelled -> {
                previous
            }
        }

    private const val DEFAULT_GITHUB_CHANNEL = "github"
}
