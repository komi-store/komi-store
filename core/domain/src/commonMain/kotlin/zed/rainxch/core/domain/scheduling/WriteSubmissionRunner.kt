package zed.rainxch.core.domain.scheduling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

const val DEFAULT_WRITE_SUBMISSION_TIMEOUT_MS = 15_000L

sealed interface WriteOutcome<out T> {
    data class Succeeded<T>(
        val value: T,
    ) : WriteOutcome<T>

    data object AlreadyInFlight : WriteOutcome<Nothing>

    data class TimedOut(
        val timeoutMs: Long,
    ) : WriteOutcome<Nothing>

    data class Failed(
        val error: Throwable,
    ) : WriteOutcome<Nothing>
}

// Runs user-committed write operations in a long-lived SupervisorJob scope with a hard timeout,
// zero automatic retries, and per-key single-flight protection so dismissing a sheet cannot abort
// an in-flight write and double-taps cannot duplicate side effects.
class WriteSubmissionRunner(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val timeoutMs: Long = DEFAULT_WRITE_SUBMISSION_TIMEOUT_MS,
) {
    private val lock = Any()
    private val inFlightKeys = mutableSetOf<String>()

    fun isInFlight(key: String): Boolean = synchronized(lock) { key in inFlightKeys }

    fun <T> submit(
        key: String,
        block: suspend () -> Result<T>,
        onOutcome: suspend (WriteOutcome<T>) -> Unit = {},
    ): Job? {
        val claimed = synchronized(lock) { inFlightKeys.add(key) }
        if (!claimed) {
            scope.launch {
                onOutcome(WriteOutcome.AlreadyInFlight)
            }
            return null
        }
        return scope.launch {
            val outcome = runSingleAttempt(key, block)
            onOutcome(outcome)
        }
    }

    suspend fun <T> execute(
        key: String,
        block: suspend () -> Result<T>,
    ): WriteOutcome<T> {
        val claimed = synchronized(lock) { inFlightKeys.add(key) }
        if (!claimed) return WriteOutcome.AlreadyInFlight
        return runSingleAttempt(key, block)
    }

    @Suppress("TooGenericExceptionCaught", "NestedBlockDepth")
    private suspend fun <T> runSingleAttempt(
        key: String,
        block: suspend () -> Result<T>,
    ): WriteOutcome<T> =
        try {
            val result =
                withContext(RequestResidencyElement(RequestResidency.BackgroundResident)) {
                    withTimeout(timeoutMs) { block() }
                }
            if (result.isSuccess) {
                WriteOutcome.Succeeded(result.getOrThrow())
            } else {
                val error = result.exceptionOrNull() ?: IllegalStateException("Write failed")
                if (error is CancellationException) {
                    if (currentCoroutineContext().isActive) {
                        WriteOutcome.Failed(error)
                    } else {
                        throw error
                    }
                } else {
                    WriteOutcome.Failed(error)
                }
            }
        } catch (_: TimeoutCancellationException) {
            WriteOutcome.TimedOut(timeoutMs)
        } catch (e: CancellationException) {
            if (currentCoroutineContext().isActive) WriteOutcome.Failed(e) else throw e
        } catch (e: Exception) {
            WriteOutcome.Failed(e)
        } finally {
            synchronized(lock) {
                inFlightKeys.remove(key)
            }
        }
}
