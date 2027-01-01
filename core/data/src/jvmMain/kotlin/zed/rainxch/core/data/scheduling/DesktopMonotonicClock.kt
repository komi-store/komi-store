package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Desktop System.nanoTime pauses during OS suspend; positive wall-clock jumps over 5s
// are added back so cooldowns and bans continue advancing across sleep/wake cycles.
class DesktopMonotonicClock(
    private val nanoTimeSource: () -> Long = System::nanoTime,
    private val wallTimeSource: () -> Long = System::currentTimeMillis,
    private val onSleepWake: (Long) -> Unit = {},
) : MonotonicClock {
    private val lock = Any()
    private val _sleepWakeGeneration = MutableStateFlow(0L)
    private var lastNanoMs: Long = nanoTimeSource() / NANOS_PER_MILLI
    private var lastWallMs: Long = wallTimeSource()
    private var monotonicMs: Long = 0L
    private var sleepCompensationMs: Long = 0L
    private var lastCompensationDelta: Long = 0L

    override val sleepWakeGeneration: StateFlow<Long> = _sleepWakeGeneration.asStateFlow()

    override fun nowMs(): Long {
        var sleepJumpMs = 0L
        val current =
            synchronized(lock) {
                val rawNanoMs = nanoTimeSource() / NANOS_PER_MILLI
                val rawWallMs = wallTimeSource()
                val nanoDeltaMs = (rawNanoMs - lastNanoMs).coerceAtLeast(0L)
                val wallDeltaMs = rawWallMs - lastWallMs
                lastNanoMs = rawNanoMs
                lastWallMs = rawWallMs
                if (wallDeltaMs > 0L && wallDeltaMs - nanoDeltaMs > SLEEP_JUMP_THRESHOLD_MS) {
                    sleepJumpMs = wallDeltaMs - nanoDeltaMs
                    sleepCompensationMs += sleepJumpMs
                    lastCompensationDelta = sleepJumpMs
                    monotonicMs += nanoDeltaMs + sleepJumpMs
                    _sleepWakeGeneration.value += 1L
                } else {
                    monotonicMs += nanoDeltaMs
                }
                monotonicMs
            }
        if (sleepJumpMs > 0L) {
            onSleepWake(sleepJumpMs)
        }
        return current
    }

    override fun wallNowMs(): Long = wallTimeSource()

    override fun lastSleepCompensationDeltaMs(): Long = synchronized(lock) { lastCompensationDelta }

    companion object {
        const val SLEEP_JUMP_THRESHOLD_MS = 5_000L
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
