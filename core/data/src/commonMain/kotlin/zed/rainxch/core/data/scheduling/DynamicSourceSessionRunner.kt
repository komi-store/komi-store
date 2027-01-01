package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.domain.scheduling.DynamicSessionOutcome
import zed.rainxch.core.domain.scheduling.DynamicSourceProfile
import zed.rainxch.core.domain.scheduling.DynamicStepDirective
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SourceDisplayPayload
import zed.rainxch.core.domain.scheduling.TaskDemand

// Executes a multi-step JS dynamic-source session with strict lease separation:
// at most 1 HTTP step admitted at a time, lease released before sandbox parsing (0 slots held),
// and zero slot/queue residency while suspended for a user challenge.
internal class DynamicSourceSessionRunner(
    private val gateway: NetworkGateway,
) {
    private val executor = GatewayHttpExecutor(gateway)

    data class HttpStepResponse(
        val statusCode: Int,
        val body: String,
    )

    data class SessionParams(
        val sourceKey: String,
        val operationId: String,
        val demand: TaskDemand = TaskDemand.ForegroundNeeded,
        val userInitiated: Boolean = false,
        val trafficClass: NetworkTrafficClass = NetworkTrafficClass.InteractiveUi,
        val maxSteps: Int = DEFAULT_MAX_STEPS,
    )

    @Suppress("ReturnCount")
    suspend fun run(
        params: SessionParams,
        initialDirective: DynamicStepDirective,
        fetchHttp: suspend (DynamicStepDirective.RequestNextHop) -> HttpStepResponse,
        parseStep: suspend (DynamicStepDirective.RequestNextHop, HttpStepResponse) -> DynamicStepDirective,
        awaitUserChallenge: suspend (DynamicStepDirective.SuspendForUserChallenge) -> DynamicStepDirective,
    ): DynamicSessionOutcome {
        var directive: DynamicStepDirective = initialDirective
        var stepIndex = 0

        while (stepIndex < params.maxSteps) {
            stepIndex += 1
            when (val current = directive) {
                is DynamicStepDirective.Complete -> {
                    return DynamicSessionOutcome.Completed(sanitize(current.display))
                }

                is DynamicStepDirective.Fail -> {
                    return handleFailDirective(current)
                }

                is DynamicStepDirective.SuspendForUserChallenge -> {
                    val sanitizedChallenge = current.copy(display = current.display?.let(::sanitize))
                    directive = awaitUserChallenge(sanitizedChallenge)
                }

                is DynamicStepDirective.RequestNextHop -> {
                    val stepResult = executeHttpStep(params, stepIndex, current, fetchHttp, parseStep)
                    stepResult.terminal?.let { return it }
                    directive = stepResult.nextDirective ?: return DynamicSessionOutcome.Failed(FailureCode.Unexpected)
                }
            }
        }
        return DynamicSessionOutcome.Failed(FailureCode.Unexpected, detail = "maxStepsExceeded")
    }

    private suspend fun executeHttpStep(
        params: SessionParams,
        stepIndex: Int,
        hop: DynamicStepDirective.RequestNextHop,
        fetchHttp: suspend (DynamicStepDirective.RequestNextHop) -> HttpStepResponse,
        parseStep: suspend (DynamicStepDirective.RequestNextHop, HttpStepResponse) -> DynamicStepDirective,
    ): StepExecution {
        val egress =
            NetworkEgress(
                host = hop.host,
                credentialGroup = hop.credentialGroup,
                trafficClass = params.trafficClass,
                source = NetworkSource.Browse,
                sourceKey = params.sourceKey,
            )
        val context =
            NetworkAttemptContext(
                operationId = params.operationId,
                owner = "DynamicSourceSessionRunner",
                attemptId = "step-$stepIndex",
                demand = params.demand,
                userInitiated = params.userInitiated,
            )
        val stepTimeoutMs =
            gateway.dynamicSourceProfile(params.sourceKey)?.stepTimeoutMs
                ?: DynamicSourceProfile.DEFAULT_STEP_TIMEOUT_MS
        return when (
            val execution =
                executor.executeDeferred(egress, context) {
                    withTimeoutOrNull(stepTimeoutMs) {
                        fetchHttp(hop)
                    } ?: throw DynamicStepTimeoutException("stepTimeout:${stepTimeoutMs}ms")
                }
        ) {
            is GatewayHttpExecutor.Execution.Completed -> {
                val nextDirective = parseStep(hop, execution.value)
                gateway.reportSignal(
                    egress = egress,
                    signal = signalForDirective(nextDirective),
                    context = context,
                )
                StepExecution(nextDirective = nextDirective)
            }

            is GatewayHttpExecutor.Execution.Refused -> {
                StepExecution(terminal = refusedOutcome(execution.admission))
            }

            is GatewayHttpExecutor.Execution.Failed -> {
                StepExecution(
                    terminal = DynamicSessionOutcome.Failed(execution.code, execution.error::class.simpleName),
                )
            }
        }
    }

    // A 200 response is only a transport success; the parsed directive decides whether it was a
    // real success or a fake-200/hijack page that must accumulate ChannelGate failures.
    private fun signalForDirective(directive: DynamicStepDirective): AdapterSignal =
        when (directive) {
            is DynamicStepDirective.Fail -> {
                if (directive.penalizeChannel) {
                    AdapterSignal.HardFail(directive.detail ?: "jsStepFailed", isConnectivityError = false)
                } else {
                    AdapterSignal.Ok
                }
            }

            else -> {
                AdapterSignal.Ok
            }
        }

    private fun handleFailDirective(fail: DynamicStepDirective.Fail): DynamicSessionOutcome.Failed =
        DynamicSessionOutcome.Failed(
            code = if (fail.penalizeChannel) FailureCode.NetworkUnreachable else FailureCode.TargetNotFound,
            detail = fail.detail,
            display = fail.display?.let(::sanitize),
        )

    private fun refusedOutcome(admission: NetworkGateway.Admission): DynamicSessionOutcome.Failed =
        when (admission) {
            is NetworkGateway.Admission.FailFast -> DynamicSessionOutcome.Failed(admission.code, admission.reason)
            is NetworkGateway.Admission.SwitchHop -> DynamicSessionOutcome.Failed(admission.code, admission.reason)
            is NetworkGateway.Admission.DeferUntil -> DynamicSessionOutcome.Failed(FailureCode.CooldownActive, admission.reason)
            is NetworkGateway.Admission.WaitSignal -> DynamicSessionOutcome.Failed(FailureCode.NetworkUnreachable, admission.reason)
            is NetworkGateway.Admission.Grant -> DynamicSessionOutcome.Failed(FailureCode.Unexpected, "unexpectedGrant")
        }

    private fun sanitize(payload: SourceDisplayPayload): SourceDisplayPayload =
        SourceDisplayPayload.sanitized(
            title = payload.title,
            extractedText = payload.extractedText,
            attributes = payload.attributes,
        )

    private class StepExecution(
        val nextDirective: DynamicStepDirective? = null,
        val terminal: DynamicSessionOutcome? = null,
    )

    private class DynamicStepTimeoutException(
        message: String,
    ) : RuntimeException(message)

    companion object {
        const val DEFAULT_MAX_STEPS = 12
    }
}
