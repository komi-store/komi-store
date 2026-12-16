package zed.rainxch.details.presentation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReleaseWindowGateTest {
    @Test
    fun onlyOneReleaseWindowCanBeAdmittedAtATime() {
        val gate = ReleaseWindowGate()

        val first = gate.tryAcquire(ReleaseWindowOwner.Refresh)
        val second = gate.tryAcquire(ReleaseWindowOwner.Retry)

        assertNotNull(first)
        assertNull(second)
        assertTrue(gate.isActive(first))
    }

    @Test
    fun ownerReleasesWindowAndNextRequestCanStart() {
        val gate = ReleaseWindowGate()
        val first = gate.tryAcquire(ReleaseWindowOwner.Deferred)!!

        gate.release(first)
        val second = gate.tryAcquire(ReleaseWindowOwner.Refresh)

        assertNotNull(second)
        assertTrue(gate.isActive(second))
        assertFalse(gate.isActive(first))
    }

    @Test
    fun staleCompletionCannotClearNewerWindow() {
        val gate = ReleaseWindowGate()
        val first = gate.tryAcquire(ReleaseWindowOwner.Retry)!!
        gate.release(first)
        val second = gate.tryAcquire(ReleaseWindowOwner.Refresh)!!

        gate.release(first)

        assertTrue(gate.isActive(second))
        assertFalse(gate.isActive(first))
    }

    @Test
    fun advancePageGenerationInvalidatesActiveWindowRevalidationAndReadmeTokens() {
        val gate = ReleaseWindowGate()
        val gen1 = gate.advancePageGeneration()
        val lease = gate.tryAcquire(ReleaseWindowOwner.Initial)!!
        val readmeToken = gate.nextReadmeToken()

        assertTrue(gate.isPageCurrent(gen1))
        assertTrue(gate.isWindowCurrent(gen1, lease.windowToken))
        assertTrue(gate.isReadmeCurrent(gen1, readmeToken))

        val gen2 = gate.advancePageGeneration()

        assertTrue(gen2 > gen1)
        assertFalse(gate.isPageCurrent(gen1))
        assertFalse(gate.isActive(lease))
        assertFalse(gate.isWindowCurrent(gen1, lease.windowToken))
        assertFalse(gate.isReadmeCurrent(gen1, readmeToken))

        val newLease = gate.tryAcquire(ReleaseWindowOwner.Initial)
        assertNotNull(newLease)
        assertEquals(gen2, newLease.pageGeneration)
        assertTrue(gate.isActive(newLease))
    }

    @Test
    fun refreshCanPreemptInitialWindowButSerializesAgainstActiveUserWindows() {
        val gate = ReleaseWindowGate()
        val initial = gate.tryAcquire(ReleaseWindowOwner.Initial)!!

        val refresh = gate.tryAcquireOrPreemptInitial(ReleaseWindowOwner.Refresh)
        assertNotNull(refresh)
        assertFalse(gate.isActive(initial))
        assertTrue(gate.isActive(refresh))

        val overlappingRefresh = gate.tryAcquireOrPreemptInitial(ReleaseWindowOwner.Refresh)
        assertNull(overlappingRefresh)
        assertTrue(gate.isActive(refresh))
    }
}
