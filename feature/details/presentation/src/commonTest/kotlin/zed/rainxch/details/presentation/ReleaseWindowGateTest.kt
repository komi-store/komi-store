package zed.rainxch.details.presentation

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReleaseWindowGateTest {
    @Test
    fun `only one release window can be admitted`() {
        val gate = ReleaseWindowGate()

        val first = gate.tryAcquire()
        val second = gate.tryAcquire()

        assertNotNull(first)
        assertNull(second)
        assertTrue(gate.isActive(first))
    }

    @Test
    fun `the owner releases the window and the next request can start`() {
        val gate = ReleaseWindowGate()
        val first = gate.tryAcquire()!!

        gate.release(first)
        val second = gate.tryAcquire()

        assertNotNull(second)
        assertTrue(gate.isActive(second))
    }

    @Test
    fun `a stale completion cannot clear a newer window`() {
        val gate = ReleaseWindowGate()
        val first = gate.tryAcquire()!!
        gate.release(first)
        val second = gate.tryAcquire()!!

        gate.release(first)

        assertTrue(gate.isActive(second))
        assertFalse(gate.isActive(first))
    }
}
