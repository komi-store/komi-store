package zed.rainxch.core.data.network

import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Clock

object BackendRateLimitTracker {
    private const val PREEMPT_THRESHOLD = 10

    data class Snapshot(
        val remaining: Int? = null,
        val resetEpochSec: Long? = null,
        val limit: Int? = null,
        val retryAfterHeader: String? = null,
        val httpDateHeader: String? = null,
        val isRateLimited: Boolean = false,
        val recordedAtEpochMs: Long? = null,
    )

    private val state = MutableStateFlow(Snapshot())

    fun record(
        response: HttpResponse,
        bodyRetryAfterSeconds: Long? = null,
    ) {
        val parsed = parseHeaders(response, bodyRetryAfterSeconds) ?: return
        val nowMs = Clock.System.now().toEpochMilliseconds()
        state.update { current -> applyParsed(current, parsed, nowMs) }
    }

    fun clear() {
        state.value = Snapshot()
    }

    internal fun updateSnapshotForTest(snapshot: Snapshot) {
        state.value = snapshot
    }

    internal fun resetForTest() {
        clear()
    }

    fun shouldPreempt(): Boolean {
        val snapshot = state.value
        val r = snapshot.remaining ?: return false
        if (r > PREEMPT_THRESHOLD) return false
        val resetSec = snapshot.resetEpochSec ?: return r <= 0
        val now = Clock.System.now().epochSeconds
        return resetSec > now
    }

    fun snapshot(): Snapshot = state.value

    private fun parseHeaders(
        response: HttpResponse,
        bodyRetryAfterSeconds: Long?,
    ): ParsedHeaders? {
        val is429 = response.status == HttpStatusCode.TooManyRequests
        val remaining = response.headers["X-RateLimit-Remaining"]?.toIntOrNull()
        val resetEpoch = response.headers["X-RateLimit-Reset"]?.toLongOrNull()
        val limit = response.headers["X-RateLimit-Limit"]?.toIntOrNull()
        val retryAfter = response.headers[HttpHeaders.RetryAfter] ?: bodyRetryAfterSeconds?.toString()
        val httpDate = response.headers[HttpHeaders.Date]
        val hasQuotaHeader = remaining != null || resetEpoch != null || limit != null
        val hasAnySignal = is429 || hasQuotaHeader || retryAfter != null
        return if (hasAnySignal) {
            ParsedHeaders(is429, remaining, resetEpoch, limit, retryAfter, httpDate)
        } else {
            null
        }
    }

    private fun applyParsed(
        current: Snapshot,
        parsed: ParsedHeaders,
        nowMs: Long,
    ): Snapshot =
        if (parsed.is429) {
            current.copy(
                remaining = parsed.remaining ?: 0,
                resetEpochSec = parsed.resetEpoch,
                limit = parsed.limit ?: current.limit,
                retryAfterHeader = parsed.retryAfter,
                httpDateHeader = parsed.httpDate,
                isRateLimited = true,
                recordedAtEpochMs = nowMs,
            )
        } else {
            val clearedLimit = parsed.remaining != null && parsed.remaining > 0
            current.copy(
                remaining = parsed.remaining ?: current.remaining,
                resetEpochSec = parsed.resetEpoch ?: current.resetEpochSec,
                limit = parsed.limit ?: current.limit,
                retryAfterHeader = if (clearedLimit) null else parsed.retryAfter ?: current.retryAfterHeader,
                httpDateHeader = parsed.httpDate ?: current.httpDateHeader,
                isRateLimited = if (clearedLimit) false else current.isRateLimited,
                recordedAtEpochMs = nowMs,
            )
        }

    private class ParsedHeaders(
        val is429: Boolean,
        val remaining: Int?,
        val resetEpoch: Long?,
        val limit: Int?,
        val retryAfter: String?,
        val httpDate: String?,
    )
}
