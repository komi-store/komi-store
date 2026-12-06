package zed.rainxch.core.domain.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DiagnosticCapacityTest {
    @Test
    fun the_default_is_one_four_mib_budget() {
        assertEquals(4L, DiagnosticCapacity.DEFAULT.mebibytes)
        assertEquals(4L * 1024L * 1024L, DiagnosticCapacity.DEFAULT.bytes)
    }

    @Test
    fun parse_rejects_below_minimum_and_non_integers() {
        assertNull(DiagnosticCapacity.parse("3"))
        assertNull(DiagnosticCapacity.parse("4.5"))
        assertNull(DiagnosticCapacity.parse(""))
        assertNull(DiagnosticCapacity.parse("abc"))
        assertEquals(4L, DiagnosticCapacity.parse("4")?.mebibytes)
        assertEquals(10L, DiagnosticCapacity.parse(" 010 ")?.mebibytes)
    }

    @Test
    fun every_integer_mib_above_the_minimum_has_the_same_total_budget() {
        for (mib in DiagnosticCapacity.MIN_MEBIBYTES..128L) {
            val capacity = DiagnosticCapacity(mib)
            assertEquals(mib * 1024L * 1024L, capacity.bytes)
        }
    }
}
