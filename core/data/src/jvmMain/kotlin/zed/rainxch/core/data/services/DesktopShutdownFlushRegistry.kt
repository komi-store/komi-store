package zed.rainxch.core.data.services

import zed.rainxch.core.data.download.ActiveTransferTracker
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

// Registers a single JVM shutdown hook that flushes active desktop .part streams and persists
// .part.meta sidecars within a strict <= 500ms budget on window close or SIGTERM.
class DesktopShutdownFlushRegistry(
    registerRuntimeHook: Boolean = true,
) : ActiveTransferTracker {
    private val activeHandles = ConcurrentHashMap<String, () -> Unit>()
    private val hookRegistered = AtomicBoolean(false)

    init {
        if (registerRuntimeHook) {
            ensureHookRegistered()
        }
    }

    private fun ensureHookRegistered() {
        if (!hookRegistered.compareAndSet(false, true)) return
        try {
            Runtime.getRuntime().addShutdownHook(
                Thread(
                    { flushAllForShutdown(DEFAULT_SHUTDOWN_TIMEOUT_MS) },
                    "komi-download-shutdown-flush",
                ),
            )
        } catch (_: IllegalStateException) {
            // JVM shutdown is already in progress.
        }
    }

    override fun onStreamOpened(
        downloadId: String,
        flushAction: () -> Unit,
    ) {
        activeHandles[downloadId] = flushAction
    }

    override fun onStreamClosed(downloadId: String) {
        activeHandles.remove(downloadId)
    }

    fun activeCount(): Int = activeHandles.size

    @Suppress("TooGenericExceptionCaught")
    fun flushAllForShutdown(timeoutMs: Long = DEFAULT_SHUTDOWN_TIMEOUT_MS): Int {
        val snapshot = activeHandles.values.toList()
        if (snapshot.isEmpty()) return 0
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))
        val flushed = AtomicInteger(0)
        val latch = CountDownLatch(snapshot.size)
        val workers =
            snapshot.map { flushAction ->
                Thread(
                    {
                        try {
                            flushAction()
                            flushed.incrementAndGet()
                        } catch (_: Exception) {
                            // Best-effort flush during process termination.
                        } finally {
                            latch.countDown()
                        }
                    },
                    "komi-part-flush",
                ).apply {
                    isDaemon = true
                    start()
                }
            }
        val remainingNanos = (deadlineNanos - System.nanoTime()).coerceAtLeast(0L)
        try {
            latch.await(remainingNanos, TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (latch.count > 0L) {
            workers.forEach { it.interrupt() }
        }
        return flushed.get()
    }

    companion object {
        const val DEFAULT_SHUTDOWN_TIMEOUT_MS = 500L
    }
}
