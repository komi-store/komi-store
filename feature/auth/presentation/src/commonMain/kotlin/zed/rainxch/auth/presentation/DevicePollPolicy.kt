package zed.rainxch.auth.presentation

internal class DevicePollPolicy(
    private val minIntervalSec: Int,
    private val rateLimitCooldownMs: Long,
    private val nowMs: () -> Long,
) {
    private var intervalMs: Long = 0L
    private var lastPollStartedAtMs: Long = 0L
    private var rateLimitedUntilMs: Long = 0L
    private var inFlight: Boolean = false

    val currentIntervalMs: Long
        get() = intervalMs

    fun begin(serverIntervalSec: Int) {
        intervalMs = maxOf(serverIntervalSec, minIntervalSec, MIN_INTERVAL_SEC) * MS_PER_SECOND
        lastPollStartedAtMs = nowMs()
        inFlight = false
    }

    fun isRateLimited(): Boolean = nowMs() < rateLimitedUntilMs

    fun canStartPoll(): Boolean {
        val now = nowMs()
        return intervalMs > 0L &&
            !inFlight &&
            now >= rateLimitedUntilMs &&
            now - lastPollStartedAtMs >= intervalMs
    }

    fun tryStartPoll(): Boolean {
        if (!canStartPoll()) return false
        inFlight = true
        lastPollStartedAtMs = nowMs()
        return true
    }

    fun finishPoll() {
        inFlight = false
    }

    fun onSlowDown() {
        if (intervalMs < MAX_INTERVAL_MS) {
            intervalMs = (intervalMs + SLOW_DOWN_STEP_MS).coerceAtMost(MAX_INTERVAL_MS)
        }
    }

    fun onRateLimited() {
        rateLimitedUntilMs = nowMs() + rateLimitCooldownMs
    }

    fun onSuccess() {
        rateLimitedUntilMs = 0L
    }

    companion object {
        private const val MIN_INTERVAL_SEC = 1
        private const val MS_PER_SECOND = 1000L
        private const val SLOW_DOWN_STEP_MS = 5_000L
        private const val MAX_INTERVAL_MS = 120_000L
    }
}
