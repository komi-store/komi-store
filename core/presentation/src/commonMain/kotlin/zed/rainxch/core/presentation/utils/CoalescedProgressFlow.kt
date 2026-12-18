package zed.rainxch.core.presentation.utils

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch

const val DEFAULT_PROGRESS_COALESCE_WINDOW_MS = 120L

sealed interface ProgressSignal<out K, out V> {
    val key: K

    data class Update<K, V>(
        override val key: K,
        val value: V,
    ) : ProgressSignal<K, V>

    data class Terminal<K, V>(
        override val key: K,
        val value: V?,
    ) : ProgressSignal<K, V>
}

class CoalescedProgressDispatcher<K, V> internal constructor(
    private val scope: CoroutineScope,
    private val windowMs: Long,
    private val delayFn: suspend (Long) -> Unit,
    private val onEmission: ((Map<K, V>) -> Unit)?,
) {
    constructor(
        scope: CoroutineScope,
        windowMs: Long = DEFAULT_PROGRESS_COALESCE_WINDOW_MS,
        delayFn: suspend (Long) -> Unit = { durationMs -> delay(durationMs) },
    ) : this(
        scope = scope,
        windowMs = windowMs,
        delayFn = delayFn,
        onEmission = null,
    )

    private val lock = Any()
    private val _values = MutableStateFlow<Map<K, V>>(emptyMap())
    val values: StateFlow<Map<K, V>> = _values.asStateFlow()

    private var committed: Map<K, V> = emptyMap()
    private var pending: Map<K, V> = emptyMap()
    private var flushGeneration: Long = 0L
    private var flushJob: Job? = null

    fun submitProgress(
        key: K,
        value: V,
    ) {
        val jobToStart =
            synchronized(lock) {
                if (windowMs <= 0L) {
                    if (committed[key] != value || key in pending) {
                        committed = committed + (key to value)
                        pending = pending - key
                        publishLocked(committed)
                    }
                    null
                } else {
                    submitWindowedLocked(key, value)
                }
            }
        jobToStart?.start()
    }

    private fun submitWindowedLocked(
        key: K,
        value: V,
    ): Job? {
        val unchanged = if (key in pending) pending[key] == value else committed[key] == value
        if (unchanged) return null
        pending = pending + (key to value)
        return if (flushJob?.isActive == true) {
            null
        } else {
            val token = ++flushGeneration
            val scheduled =
                scope.launch(start = CoroutineStart.LAZY) {
                    delayFn(windowMs)
                    commitPending(token)
                }
            flushJob = scheduled
            scheduled
        }
    }

    fun submitTerminal(
        key: K,
        value: V?,
    ) {
        synchronized(lock) {
            val updatedCommitted =
                if (value == null) {
                    committed - key
                } else {
                    committed + (key to value)
                }
            val remainingPending = pending - key
            committed = updatedCommitted
            pending = remainingPending
            if (remainingPending.isEmpty()) {
                flushGeneration++
                flushJob?.cancel()
                flushJob = null
            }
            publishLocked(updatedCommitted)
        }
    }

    fun flushNow() {
        synchronized(lock) {
            flushGeneration++
            flushJob?.cancel()
            flushJob = null
            if (pending.isEmpty()) return
            val merged = committed + pending
            val changed = merged != committed
            committed = merged
            pending = emptyMap()
            if (changed) {
                publishLocked(merged)
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            flushGeneration++
            flushJob?.cancel()
            flushJob = null
            committed = emptyMap()
            pending = emptyMap()
            _values.value = emptyMap()
        }
    }

    private fun commitPending(token: Long) {
        synchronized(lock) {
            if (token != flushGeneration) return
            flushJob = null
            if (pending.isEmpty()) return
            val merged = committed + pending
            val changed = merged != committed
            committed = merged
            pending = emptyMap()
            if (changed) {
                publishLocked(merged)
            }
        }
    }

    private fun publishLocked(snapshot: Map<K, V>) {
        _values.value = snapshot
        onEmission?.invoke(snapshot)
    }
}

fun <K, V> Flow<ProgressSignal<K, V>>.coalesceProgress(
    windowMs: Long = DEFAULT_PROGRESS_COALESCE_WINDOW_MS,
    delayFn: suspend (Long) -> Unit = { durationMs -> delay(durationMs) },
): Flow<Map<K, V>> =
    channelFlow {
        val emissions = Channel<Map<K, V>>(Channel.UNLIMITED)
        val dispatcher =
            CoalescedProgressDispatcher<K, V>(
                scope = this,
                windowMs = windowMs,
                delayFn = delayFn,
                onEmission = { snapshot -> emissions.trySend(snapshot) },
            )
        val forwardJob =
            launch {
                for (snapshot in emissions) {
                    send(snapshot)
                }
            }
        try {
            collect { signal ->
                when (signal) {
                    is ProgressSignal.Update -> dispatcher.submitProgress(signal.key, signal.value)
                    is ProgressSignal.Terminal -> dispatcher.submitTerminal(signal.key, signal.value)
                }
            }
            dispatcher.flushNow()
        } finally {
            emissions.close()
        }
        forwardJob.join()
    }
