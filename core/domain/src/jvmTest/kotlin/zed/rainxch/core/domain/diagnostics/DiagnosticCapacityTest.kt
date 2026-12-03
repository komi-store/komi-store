package zed.rainxch.core.domain.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DiagnosticCapacityTest {
    @Test
    fun every_integer_mib_from_the_minimum_allocates_exactly() {
        for (mib in DiagnosticCapacity.MIN_MEBIBYTES..128L) {
            val capacity = DiagnosticCapacity(mib)
            assertEquals(capacity.bytes, DiagnosticSeverity.entries.sumOf { capacity.budget(it) })
        }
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
    fun four_mib_matches_the_contract_split() {
        val capacity = DiagnosticCapacity(4)
        assertEquals(512L * 1024L, capacity.budget(DiagnosticSeverity.DEBUG))
        assertEquals(1024L * 1024L, capacity.budget(DiagnosticSeverity.INFO))
        assertEquals(1280L * 1024L, capacity.budget(DiagnosticSeverity.WARN))
        assertEquals(1280L * 1024L, capacity.budget(DiagnosticSeverity.ERROR))
    }
}
