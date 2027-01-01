package zed.rainxch.core.data.local.db.compat

private const val MAX_GAPS = 1_000
private val JUMPS = listOf(0L) + generateSequence(1L) { jump -> jump * 2 }.takeWhile { jump -> jump > 0 }

private class RowScan(
    val rowIds: List<Long>,
    val gaps: List<LongRange>,
)

// A scan stops at a damaged page, although SQLite can still enter the table behind it. Longer and longer
// jumps from both ends of the gap find the next readable stretch. Every stretch is sorted by row id.
internal fun SqlConnection.readableRowIds(table: String): List<List<Long>> {
    val stretches = mutableListOf<List<Long>>()
    // Ids of other forges are negative. Starting on both sides of zero keeps the jumps close to the real ids,
    // and without the two outermost ids the neighbours of every row id are still a Long.
    val gaps = ArrayDeque(listOf(Long.MIN_VALUE + 1..-1L, 0L..<Long.MAX_VALUE))
    var visitedGaps = 0
    while (gaps.isNotEmpty() && visitedGaps < MAX_GAPS) {
        val gap = gaps.removeFirst()
        visitedGaps += 1
        val scan =
            JUMPS.firstNotNullOfOrNull { jump ->
                scanGap(table, gap, gap.first + jump, isForward = true)
                    ?: scanGap(table, gap, gap.last - jump, isForward = false)
            } ?: continue
        if (scan.rowIds.isNotEmpty()) stretches += scan.rowIds.sorted()
        gaps += scan.gaps.filterNot { rest -> rest.isEmpty() }
    }
    return stretches
}

private fun SqlConnection.scanGap(
    table: String,
    gap: LongRange,
    start: Long,
    isForward: Boolean,
): RowScan? {
    val rowIds = mutableListOf<Long>()
    val range = if (isForward) start..gap.last else gap.first..start
    val isReadable =
        start in gap &&
            succeeds {
                query(DatabaseSql.rowIds(table, range, isForward)) { rows ->
                    while (rows.step()) rowIds += rows.long(0)
                }
            }
    if (rowIds.isEmpty() && !isReadable) return null
    val jumpedOver = if (isForward) gap.first..<start else start + 1..gap.last
    val behindDamage =
        when {
            isReadable -> LongRange.EMPTY
            isForward -> rowIds.last() + 1..gap.last
            else -> gap.first..<rowIds.last()
        }
    return RowScan(rowIds, listOf(jumpedOver, behindDamage))
}
