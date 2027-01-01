package zed.rainxch.core.data.repository

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import zed.rainxch.core.domain.model.error.RateLimitInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class RateLimitDialogDeduplicationTest {
    @Test
    fun same_reset_timestamp_emits_only_once_per_window(): Unit =
        runBlocking {
            val repo = RateLimitRepositoryImpl(TestTimeSource())
            val emitted = mutableListOf<RateLimitInfo>()
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    repo.rateLimitExhaustedEvent.collect { emitted += it }
                }

            val firstWindow = RateLimitInfo(limit = 60, remaining = 0, resetTimestamp = 2_000_000_000L, resource = "core")
            repeat(5) {
                repo.updateRateLimit(firstWindow, notifyExhausted = true)
            }
            yield()
            assertEquals(1, emitted.size, "Same resetTimestamp must trigger at most 1 dialog event")

            // New reset window emits again.
            val nextWindow = firstWindow.copy(resetTimestamp = 2_000_003_600L)
            repo.updateRateLimit(nextWindow, notifyExhausted = true)
            yield()
            assertEquals(2, emitted.size)
            job.cancel()
        }

    @Test
    fun retry_after_window_deduplicates_while_active_and_expires_monotonically(): Unit =
        runBlocking {
            val timeSource = TestTimeSource()
            val repo = RateLimitRepositoryImpl(timeSource)
            val emitted = mutableListOf<RateLimitInfo>()
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    repo.rateLimitExhaustedEvent.collect { emitted += it }
                }

            val retryOnly =
                RateLimitInfo(
                    limit = 0,
                    remaining = 0,
                    resetTimestamp = 0L,
                    resource = "backend",
                    retryAfterSeconds = 30L,
                )
            repo.updateRateLimit(retryOnly, notifyExhausted = true)
            yield()
            assertTrue(repo.isCurrentlyLimited(), "Active Retry-After window must report limited")
            assertEquals(1, emitted.size)

            timeSource += 15.seconds
            repo.updateRateLimit(retryOnly, notifyExhausted = true)
            yield()
            assertTrue(repo.isCurrentlyLimited())
            assertEquals(1, emitted.size, "Repeated 429 inside active Retry-After window must not re-emit")

            // Advance past the refreshed 30s deadline -> window genuinely expires.
            timeSource += 31.seconds
            assertFalse(repo.isCurrentlyLimited(), "Retry-After window must expire after monotonic deadline")

            repo.updateRateLimit(retryOnly, notifyExhausted = true)
            yield()
            assertTrue(repo.isCurrentlyLimited())
            assertEquals(2, emitted.size, "New 429 after expiry must emit again")
            job.cancel()
        }

    @Test
    fun alternating_backend_and_core_429_do_not_ping_pong_dialog(): Unit =
        runBlocking {
            val timeSource = TestTimeSource()
            val repo = RateLimitRepositoryImpl(timeSource)
            val emitted = mutableListOf<RateLimitInfo>()
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    repo.rateLimitExhaustedEvent.collect { emitted += it }
                }

            val core = RateLimitInfo(limit = 60, remaining = 0, resetTimestamp = 2_000_000_000L, resource = "core")
            val backend = RateLimitInfo(limit = 0, remaining = 0, resetTimestamp = 0L, resource = "backend", retryAfterSeconds = 60L)

            repeat(3) {
                repo.updateRateLimit(core, notifyExhausted = true)
                repo.updateRateLimit(backend, notifyExhausted = true)
            }
            yield()
            assertEquals(2, emitted.size, "Interleaved backend and core windows must emit once per resource, never ping-pong")
            assertEquals(listOf("core", "backend"), emitted.map { it.resource })

            // Non-exhausted update clears only that resource; clear() clears all windows.
            repo.updateRateLimit(core.copy(remaining = 59), notifyExhausted = false)
            repo.updateRateLimit(core, notifyExhausted = true)
            yield()
            assertEquals(3, emitted.size)

            repo.clear()
            repo.updateRateLimit(backend, notifyExhausted = true)
            yield()
            assertEquals(4, emitted.size)
            job.cancel()
        }
}
