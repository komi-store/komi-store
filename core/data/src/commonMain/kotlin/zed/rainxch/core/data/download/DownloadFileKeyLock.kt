package zed.rainxch.core.data.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import java.io.File
import java.util.concurrent.ConcurrentHashMap

// Serializes concurrent writes to the same destination/partial key before requesting a network
// lease. A caller that passes onWait waits for its turn however long that takes; any other caller
// gets an L1 -> L2 recheck window, so a stuck zombie fails fast as ResourceStuck.
class DownloadFileKeyLock(
    private val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
    private val l1TimeoutMs: Long = DEFAULT_L1_TIMEOUT_MS,
    private val l2TimeoutMs: Long = DEFAULT_L2_TIMEOUT_MS,
    private val onStageRecheck: ((Int) -> Unit)? = null,
) {
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun <T> withFileKeyLock(
        fileKey: String,
        operationId: String? = null,
        onWait: (() -> Unit)? = null,
        block: suspend () -> T,
    ): T {
        val mutex = locks.computeIfAbsent(fileKey) { Mutex() }
        var acquired = mutex.tryLock()
        try {
            if (!acquired && onWait != null) {
                onWait()
                mutex.lock()
                acquired = true
            }
            if (!acquired) {
                onStageRecheck?.invoke(STAGE_L1)
                acquired = tryAcquire(mutex, l1TimeoutMs)
            }
            if (!acquired) {
                onStageRecheck?.invoke(STAGE_L2)
                acquired = tryAcquire(mutex, l2TimeoutMs)
            }
            if (!acquired) {
                reportStuck(fileKey, operationId)
                throw DownloadFailureException(
                    failureCode = FailureCode.ResourceStuck,
                    message = "File key $fileKey remained locked after ${l1TimeoutMs + l2TimeoutMs}ms",
                )
            }
            return block()
        } finally {
            if (acquired) {
                mutex.unlock()
            }
        }
    }

    fun isLocked(fileKey: String): Boolean = locks[fileKey]?.isLocked == true

    private suspend fun tryAcquire(
        mutex: Mutex,
        timeoutMs: Long,
    ): Boolean {
        var locked = false
        return try {
            withTimeout(timeoutMs.coerceAtLeast(1L)) {
                mutex.lock()
                locked = true
            }
            true
        } catch (_: TimeoutCancellationException) {
            if (locked) mutex.unlock()
            false
        } catch (e: CancellationException) {
            if (locked) mutex.unlock()
            throw e
        }
    }

    private fun reportStuck(
        fileKey: String,
        operationId: String?,
    ) {
        reporter.report(
            SchedulingFallbackEvent(
                fallbackKind = FALLBACK_FILE_KEY_STUCK,
                severity = DiagnosticSeverity.WARN,
                outcome = "failed",
                detailCode = FailureCode.ResourceStuck.wireName,
                operationId = operationId,
                stage = "download-file-key-lock",
                extraData =
                    mapOf(
                        "fileKey" to fileKey,
                        "l1TimeoutMs" to l1TimeoutMs.toString(),
                        "l2TimeoutMs" to l2TimeoutMs.toString(),
                    ),
            ),
        )
    }

    companion object {
        const val DEFAULT_L1_TIMEOUT_MS = 2_000L
        const val DEFAULT_L2_TIMEOUT_MS = 6_000L
        const val FALLBACK_FILE_KEY_STUCK = "DownloadFileKeyStuck"
        const val STAGE_L1 = 1
        const val STAGE_L2 = 2

        fun fileKey(
            dir: File,
            safeName: String,
        ): String = "${dir.absolutePath}|$safeName"
    }
}
