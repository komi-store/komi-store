package zed.rainxch.core.presentation.utils

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

const val DEFAULT_SKELETON_DELAY_MS = 135L
const val DEFAULT_MIN_SKELETON_DWELL_MS = 275L

enum class UiLoadPhase {
    Idle,
    Loading,
    RetryingHop,
    Content,
    Empty,
    Error,
}

data class UiLoadBufferState(
    val phase: UiLoadPhase = UiLoadPhase.Idle,
    val showSkeleton: Boolean = false,
    val isRefreshingInBackground: Boolean = false,
    val hasContent: Boolean = false,
    val keepStaleContent: Boolean = false,
    val errorMessage: String? = null,
    val showError: Boolean = false,
)

class UiLoadBufferController(
    private val scope: CoroutineScope,
    private val skeletonDelayMs: Long = DEFAULT_SKELETON_DELAY_MS,
    private val minSkeletonDwellMs: Long = DEFAULT_MIN_SKELETON_DWELL_MS,
    private val clockMs: () -> Long = defaultMonotonicClockMs(),
    private val delayFn: suspend (Long) -> Unit = { durationMs -> delay(durationMs) },
) {
    private val lock = Any()
    private val _state = MutableStateFlow(UiLoadBufferState())
    val state: StateFlow<UiLoadBufferState> = _state.asStateFlow()

    private var generation: Long = 0L
    private var skeletonDelayJob: Job? = null
    private var settleJob: Job? = null
    private var skeletonShownAtMs: Long? = null

    fun beginLoad(hasExistingContent: Boolean) {
        var jobToStart: Job? = null
        synchronized(lock) {
            cancelTimersLocked()
            val token = ++generation
            skeletonShownAtMs = null

            if (hasExistingContent) {
                _state.value =
                    UiLoadBufferState(
                        phase = UiLoadPhase.Loading,
                        showSkeleton = false,
                        isRefreshingInBackground = true,
                        hasContent = true,
                        keepStaleContent = true,
                        errorMessage = null,
                        showError = false,
                    )
                return
            }

            _state.value =
                UiLoadBufferState(
                    phase = UiLoadPhase.Loading,
                    showSkeleton = false,
                    isRefreshingInBackground = false,
                    hasContent = false,
                    keepStaleContent = false,
                    errorMessage = null,
                    showError = false,
                )

            if (skeletonDelayMs <= 0L) {
                showSkeletonLocked(token)
            } else {
                val scheduled =
                    scope.launch(start = CoroutineStart.LAZY) {
                        delayFn(skeletonDelayMs)
                        showSkeletonFor(token)
                    }
                skeletonDelayJob = scheduled
                jobToStart = scheduled
            }
        }
        jobToStart?.start()
    }

    fun markRetryingHop() {
        synchronized(lock) {
            val current = _state.value
            if (current.phase != UiLoadPhase.Loading && current.phase != UiLoadPhase.RetryingHop) {
                return
            }
            _state.value =
                current.copy(
                    phase = UiLoadPhase.RetryingHop,
                    errorMessage = null,
                    showError = false,
                )
        }
    }

    fun completeWithContent(isEmpty: Boolean = false) {
        val target =
            UiLoadBufferState(
                phase = if (isEmpty) UiLoadPhase.Empty else UiLoadPhase.Content,
                showSkeleton = false,
                isRefreshingInBackground = false,
                hasContent = !isEmpty,
                keepStaleContent = false,
                errorMessage = null,
                showError = false,
            )
        settleTo(target)
    }

    fun completeWithError(
        message: String,
        keepExistingContent: Boolean? = null,
    ) {
        var jobToStart: Job? = null
        synchronized(lock) {
            val keep = keepExistingContent ?: _state.value.hasContent
            val target =
                UiLoadBufferState(
                    phase = UiLoadPhase.Error,
                    showSkeleton = false,
                    isRefreshingInBackground = false,
                    hasContent = keep,
                    keepStaleContent = keep,
                    errorMessage = message,
                    showError = true,
                )
            jobToStart = settleToLocked(target)
        }
        jobToStart?.start()
    }

    fun reset() {
        synchronized(lock) {
            cancelTimersLocked()
            generation++
            skeletonShownAtMs = null
            _state.value = UiLoadBufferState()
        }
    }

    private fun showSkeletonFor(token: Long) {
        synchronized(lock) {
            showSkeletonLocked(token)
        }
    }

    private fun showSkeletonLocked(token: Long) {
        val current = _state.value
        val activeLoad = current.phase == UiLoadPhase.Loading || current.phase == UiLoadPhase.RetryingHop
        if (token == generation && activeLoad && !current.keepStaleContent) {
            skeletonShownAtMs = clockMs()
            _state.value = current.copy(showSkeleton = true)
        }
    }

    private fun settleTo(target: UiLoadBufferState) {
        val jobToStart = synchronized(lock) { settleToLocked(target) }
        jobToStart?.start()
    }

    private fun settleToLocked(target: UiLoadBufferState): Job? {
        cancelTimersLocked()
        val token = ++generation
        val shownAt = skeletonShownAtMs
        if (_state.value.showSkeleton && shownAt != null && minSkeletonDwellMs > 0L) {
            val elapsed = (clockMs() - shownAt).coerceAtLeast(0L)
            val remaining = minSkeletonDwellMs - elapsed
            if (remaining > 0L) {
                val scheduled =
                    scope.launch(start = CoroutineStart.LAZY) {
                        delayFn(remaining)
                        synchronized(lock) {
                            if (token == generation) {
                                skeletonShownAtMs = null
                                _state.value = target
                            }
                        }
                    }
                settleJob = scheduled
                return scheduled
            }
        }

        skeletonShownAtMs = null
        _state.value = target
        return null
    }

    private fun cancelTimersLocked() {
        skeletonDelayJob?.cancel()
        skeletonDelayJob = null
        settleJob?.cancel()
        settleJob = null
    }
}

private fun defaultMonotonicClockMs(): () -> Long {
    val origin = TimeSource.Monotonic.markNow()
    return { origin.elapsedNow().inWholeMilliseconds }
}
