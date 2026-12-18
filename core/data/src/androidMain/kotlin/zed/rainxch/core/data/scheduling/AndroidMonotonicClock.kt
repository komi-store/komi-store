package zed.rainxch.core.data.scheduling

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// elapsedRealtime advances across Doze deep sleep and is immune to wall-clock adjustments.
class AndroidMonotonicClock : MonotonicClock {
    private val _sleepWakeGeneration = MutableStateFlow(0L)
    override val sleepWakeGeneration: StateFlow<Long> = _sleepWakeGeneration.asStateFlow()

    override fun nowMs(): Long = SystemClock.elapsedRealtime()

    override fun wallNowMs(): Long = System.currentTimeMillis()
}
