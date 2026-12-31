package zed.rainxch.core.data.scheduling

import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpStatusCode
import io.ktor.util.network.UnresolvedAddressException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.data.network.isBackgroundRequestActive
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.UserRetry

// Enforces the single-attempt gateway contract: 1 attempt = 1 lease -> immediate release in
// finally -> 1 Narrow Gate 1 signal, always rethrowing CancellationException.
class GatewayHttpExecutor(
    private val gateway: NetworkGateway,
) {
    sealed interface Execution<out T> {
        data class Completed<T>(
            val value: T,
        ) : Execution<T>

        data class Refused(
            val admission: NetworkGateway.Admission,
        ) : Execution<Nothing>

        data class Failed(
            val error: Throwable,
            val code: FailureCode,
        ) : Execution<Nothing>
    }

    private suspend fun resolveAttemptContext(attempt: NetworkAttemptContext): NetworkAttemptContext {
        val ctx = currentCoroutineContext()
        val context = if (ctx[UserRetry] != null) attempt.copy(userTappedRetry = true) else attempt
        if (context.residency != RequestResidency.Unspecified) return context
        val resolved =
            ctx[RequestResidencyElement]?.residency
                ?: if (ctx.isBackgroundRequestActive()) RequestResidency.BackgroundResident else RequestResidency.Unspecified
        return if (resolved == RequestResidency.Unspecified) context else context.copy(residency = resolved)
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun <T> execute(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        classifyResult: (T) -> AdapterSignal = { AdapterSignal.Ok },
        classifyError: (Throwable) -> Pair<AdapterSignal, FailureCode> = ::defaultClassifyError,
        block: suspend () -> T,
    ): Execution<T> {
        val effectiveContext = resolveAttemptContext(context)
        val deferred = executeDeferred(egress, effectiveContext, classifyError, block)
        if (deferred is Execution.Completed) {
            gateway.reportSignal(egress = egress, signal = classifyResult(deferred.value), context = effectiveContext)
        }
        return deferred
    }

    // Defers the success signal until the caller has classified the post-lease result (used by
    // multi-step dynamic sources that can only judge a 200 after parsing its payload).
    @Suppress("TooGenericExceptionCaught")
    suspend fun <T> executeDeferred(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        classifyError: (Throwable) -> Pair<AdapterSignal, FailureCode> = ::defaultClassifyError,
        block: suspend () -> T,
    ): Execution<T> {
        val effectiveContext = resolveAttemptContext(context)
        var granted = false
        val result =
            try {
                gateway.withLease(
                    egress = egress,
                    context = effectiveContext,
                    onGranted = { granted = true },
                ) { block() }
            } catch (e: CancellationException) {
                if (granted) {
                    withContext(NonCancellable) {
                        gateway.reportSignal(
                            egress = egress,
                            signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                            context = effectiveContext,
                        )
                    }
                }
                throw e
            } catch (e: Exception) {
                val (signal, code) = classifyError(e)
                gateway.reportSignal(egress = egress, signal = signal, context = effectiveContext)
                return Execution.Failed(e, code)
            }
        return when (result) {
            is NetworkGateway.LeaseOutcome.Refused -> {
                Execution.Refused(result.admission)
            }

            is NetworkGateway.LeaseOutcome.Executed -> {
                Execution.Completed(result.value)
            }
        }
    }

    companion object {
        @Suppress("ReturnCount")
        fun defaultClassifyError(error: Throwable): Pair<AdapterSignal, FailureCode> {
            if (error is HttpStatusException) {
                if (error.isRateLimitedResponse) {
                    return GatewayNetworkRunner.classifyThrowableSignal(error) to FailureCode.CooldownActive
                }
                val code =
                    when (error.statusCode) {
                        HttpStatusCode.Unauthorized.value,
                        HttpStatusCode.Forbidden.value,
                        -> FailureCode.AuthRequired

                        HttpStatusCode.NotFound.value,
                        HttpStatusCode.Gone.value,
                        -> FailureCode.TargetNotFound

                        HttpStatusCode.TooManyRequests.value -> FailureCode.CooldownActive

                        else -> FailureCode.NetworkUnreachable
                    }
                return GatewayNetworkRunner.classifyThrowableSignal(error) to code
            }
            val name = error::class.simpleName.orEmpty()
            val isConnectivity =
                error is HttpRequestTimeoutException ||
                    error is UnresolvedAddressException ||
                    name.contains("IOException") ||
                    name.contains("Socket") ||
                    name.contains("Timeout") ||
                    name.contains("Connect")
            val reason = name.ifEmpty { "httpError" }
            return AdapterSignal.HardFail(reason = reason, isConnectivityError = isConnectivity) to
                FailureCode.NetworkUnreachable
        }
    }
}
