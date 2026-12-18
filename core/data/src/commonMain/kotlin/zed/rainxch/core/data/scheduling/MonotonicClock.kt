package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.flow.StateFlow

interface MonotonicClock {
    val sleepWakeGeneration: StateFlow<Long>

    fun nowMs(): Long

    fun wallNowMs(): Long

    fun lastSleepCompensationDeltaMs(): Long = 0L
}
