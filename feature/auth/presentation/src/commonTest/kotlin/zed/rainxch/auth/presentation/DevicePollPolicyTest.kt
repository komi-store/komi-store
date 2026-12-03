package zed.rainxch.auth.presentation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DevicePollPolicyTest {
    private var now = 0L

    private fun policy(minIntervalSec: Int) =
        DevicePollPolicy(
            minIntervalSec = minIntervalSec,
            rateLimitCooldownMs = 60_000L,
            nowMs = { now },
        )

    @Test
    fun `mobile floor keeps a short server interval`() {
        val policy = policy(minIntervalSec = 5)

        policy.begin(serverIntervalSec = 5)

        assertEquals(5_000L, policy.currentIntervalMs)
    }

    @Test
    fun `server interval wins when it exceeds the platform floor`() {
        val policy = policy(minIntervalSec = 5)

        policy.begin(serverIntervalSec = 30)

        assertEquals(30_000L, policy.currentIntervalMs)
    }

    @Test
    fun `desktop floor raises a short server interval`() {
        val policy = policy(minIntervalSec = 20)

        policy.begin(serverIntervalSec = 5)

        assertEquals(20_000L, policy.currentIntervalMs)
    }

    @Test
    fun `first poll waits for the interval and only one poll is in flight`() {
        val policy = policy(minIntervalSec = 5)
        policy.begin(serverIntervalSec = 5)

        assertFalse(policy.tryStartPoll())
        now = 5_000L
        assertTrue(policy.tryStartPoll())
        assertFalse(policy.tryStartPoll())

        policy.finishPoll()
        now = 9_999L
        assertFalse(policy.tryStartPoll())
        now = 10_000L
        assertTrue(policy.tryStartPoll())
    }

    @Test
    fun `slow down adds five seconds until the cap`() {
        val policy = policy(minIntervalSec = 5)
        policy.begin(serverIntervalSec = 5)

        repeat(30) { policy.onSlowDown() }

        assertEquals(120_000L, policy.currentIntervalMs)
    }

    @Test
    fun `rate limit blocks polling until the cooldown expires`() {
        val policy = policy(minIntervalSec = 5)
        policy.begin(serverIntervalSec = 5)
        now = 1_000L

        policy.onRateLimited()

        assertTrue(policy.isRateLimited())
        now = 60_999L
        assertTrue(policy.isRateLimited())
        assertFalse(policy.tryStartPoll())
        now = 61_000L
        assertFalse(policy.isRateLimited())
        assertTrue(policy.tryStartPoll())
    }

    @Test
    fun `success clears the rate limit`() {
        val policy = policy(minIntervalSec = 5)
        policy.begin(serverIntervalSec = 5)
        policy.onRateLimited()
        assertTrue(policy.isRateLimited())

        policy.onSuccess()

        assertFalse(policy.isRateLimited())
    }
}
