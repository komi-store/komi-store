package zed.rainxch.core.data.scheduling

import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.util.network.UnresolvedAddressException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.scheduling.FailureCode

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

    @Suppress("TooGenericExceptionCaught")
    suspend fun <T> execute(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        classifyResult: (T) -> AdapterSignal = { AdapterSignal.Ok },
        classifyError: (Throwable) -> Pair<AdapterSignal, FailureCode> = ::defaultClassifyError,
        block: suspend () -> T,
    ): Execution<T> {
        val admission = gateway.admit(egress, context)
        if (admission !is NetworkGateway.Admission.Grant) {
            return Execution.Refused(admission)
        }
        val lease = admission.lease
        var released = false
        val outcome: Pair<AdapterSignal, Execution<T>> =
            try {
                val value = block()
                classifyResult(value) to Execution.Completed(value)
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    if (!released) {
                        released = true
                        gateway.release(lease)
                    }
                    gateway.reportSignal(
                        egress = egress,
                        signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                        context = context,
                    )
                }
                throw e
            } catch (e: Exception) {
                val (signal, code) = classifyError(e)
                signal to Execution.Failed(e, code)
            } finally {
                if (!released) {
                    released = true
                    gateway.release(lease)
                }
            }
        gateway.reportSignal(egress = egress, signal = outcome.first, context = context)
        return outcome.second
    }

    companion object {
        fun defaultClassifyError(error: Throwable): Pair<AdapterSignal, FailureCode> {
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
