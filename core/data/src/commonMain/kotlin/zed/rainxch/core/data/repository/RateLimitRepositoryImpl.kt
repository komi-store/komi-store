package zed.rainxch.core.data.repository

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.repository.RateLimitRepository
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

class RateLimitRepositoryImpl(
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : RateLimitRepository {
    private val lock = Any()
    private val activeWindows = HashMap<String, ActiveWindow>()
    private var retryWindowSeq = 0L

    private val _rateLimitState = MutableStateFlow<RateLimitInfo?>(null)
    override val rateLimitState: StateFlow<RateLimitInfo?> = _rateLimitState.asStateFlow()

    private val _rateLimitExhaustedEvent = MutableSharedFlow<RateLimitInfo>(extraBufferCapacity = EVENT_BUFFER_CAPACITY)
    override val rateLimitExhaustedEvent: SharedFlow<RateLimitInfo> = _rateLimitExhaustedEvent

    override fun updateRateLimit(
        rateLimitInfo: RateLimitInfo?,
        notifyExhausted: Boolean,
    ) {
        val shouldEmit =
            synchronized(lock) {
                _rateLimitState.value = rateLimitInfo
                when {
                    rateLimitInfo == null -> {
                        false
                    }

                    !rateLimitInfo.isExhausted -> {
                        activeWindows.remove(rateLimitInfo.resource)
                        false
                    }

                    else -> {
                        recordExhaustedWindowLocked(rateLimitInfo, notifyExhausted)
                    }
                }
            }
        if (shouldEmit && rateLimitInfo != null) {
            _rateLimitExhaustedEvent.tryEmit(rateLimitInfo)
        }
    }

    override fun getCurrentRateLimit(): RateLimitInfo? = _rateLimitState.value

    override fun isCurrentlyLimited(): Boolean =
        synchronized(lock) {
            val info = _rateLimitState.value
            when {
                info == null || !info.isExhausted -> false
                info.resetTimestamp > 0L -> info.isCurrentlyLimited()
                else -> activeWindows[info.resource]?.retryAfterDeadline?.hasNotPassedNow() == true
            }
        }

    override fun clear() {
        synchronized(lock) {
            activeWindows.clear()
            _rateLimitState.value = null
        }
    }

    private fun recordExhaustedWindowLocked(
        info: RateLimitInfo,
        notifyExhausted: Boolean,
    ): Boolean {
        val existing = activeWindows[info.resource]
        val nextWindow =
            if (info.resetTimestamp > 0L) {
                ActiveWindow(
                    windowKey = "${info.resource}:reset:${info.resetTimestamp}",
                    retryAfterDeadline = null,
                )
            } else {
                val seconds = (info.retryAfterSeconds ?: DEFAULT_RETRY_AFTER_SECONDS).coerceAtLeast(1L)
                val newDeadline = timeSource.markNow() + seconds.seconds
                val key =
                    if (existing?.retryAfterDeadline?.hasNotPassedNow() == true) {
                        existing.windowKey
                    } else {
                        retryWindowSeq += 1L
                        "${info.resource}:retry:$retryWindowSeq"
                    }
                ActiveWindow(windowKey = key, retryAfterDeadline = newDeadline)
            }
        activeWindows[info.resource] = nextWindow
        return notifyExhausted && nextWindow.windowKey != existing?.windowKey
    }

    private data class ActiveWindow(
        val windowKey: String,
        val retryAfterDeadline: TimeMark?,
    )

    private companion object {
        const val DEFAULT_RETRY_AFTER_SECONDS = 60L
        const val EVENT_BUFFER_CAPACITY = 4
    }
}
