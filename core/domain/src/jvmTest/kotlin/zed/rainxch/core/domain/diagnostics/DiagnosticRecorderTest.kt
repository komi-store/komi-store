package zed.rainxch.core.domain.diagnostics

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticRecorderTest {
    @Test
    fun records_all_four_levels_and_filters_without_changing_recording() =
        runBlocking {
            val sink = RecordingSink()
            val recorder = DiagnosticRecorder(sink, CoroutineScope(Dispatchers.Unconfined))

            DiagnosticSeverity.entries.forEach { level ->
                recorder.report(event(level))
            }
            awaitRecords(recorder, 4)

            val all = recorder.query(DiagnosticFilter())
            assertEquals(4, all.records.size)
            assertEquals(
                setOf(DiagnosticSeverity.DEBUG, DiagnosticSeverity.INFO, DiagnosticSeverity.WARN, DiagnosticSeverity.ERROR),
                all.records.map { it.level }.toSet(),
            )

            val visible = recorder.query(DiagnosticFilter(levels = setOf(DiagnosticSeverity.WARN, DiagnosticSeverity.ERROR)))
            assertEquals(2, visible.records.size)
            assertEquals(4, recorder.query(DiagnosticFilter()).records.size)
        }

    @Test
    fun one_shared_budget_clear_removes_every_level() =
        runBlocking {
            val sink = RecordingSink()
            val recorder = DiagnosticRecorder(sink, CoroutineScope(Dispatchers.Unconfined))

            assertTrue(recorder.setRetentionCapacity(DiagnosticCapacity(10)))
            assertEquals(10L * 1024L * 1024L, DiagnosticCapacity(10).bytes)

            DiagnosticSeverity.entries.forEach { recorder.report(event(it)) }
            awaitRecords(recorder, 4)
            assertTrue(recorder.clearHistory())
            assertEquals(0, recorder.query(DiagnosticFilter()).records.size)
            assertTrue(sink.content.isEmpty())
        }

    @Test
    fun operation_id_filter_is_exact() =
        runBlocking {
            val recorder = DiagnosticRecorder(RecordingSink(), CoroutineScope(Dispatchers.Unconfined))
            recorder.report(event(DiagnosticSeverity.INFO, operationId = "op-1"))
            recorder.report(event(DiagnosticSeverity.INFO, operationId = "op-2"))
            awaitRecords(recorder, 2)

            val page = recorder.query(DiagnosticFilter(operationId = "op-1"))
            assertEquals(1, page.records.size)
            assertTrue(
                page.records
                    .single()
                    .line
                    .contains("op-1"),
            )
            assertFalse(
                page.records
                    .single()
                    .line
                    .contains("op-2"),
            )
        }

    @Test
    fun flush_drains_every_level_queue_before_returning() =
        runBlocking {
            val sink = RecordingSink()
            val recorder = DiagnosticRecorder(sink, CoroutineScope(Dispatchers.Unconfined))

            DiagnosticSeverity.entries.forEach { level -> recorder.report(event(level)) }
            recorder.flush()

            assertEquals(4, recorder.query(DiagnosticFilter()).records.size)
            assertEquals(4, sink.content.lines().count { it.isNotBlank() })
        }

    private suspend fun awaitRecords(
        recorder: DiagnosticRecorder,
        count: Int,
    ) {
        repeat(100) {
            if (recorder.query(DiagnosticFilter(), limit = 100).records.size >= count) return
            delay(5)
        }
        error("recorder did not flush $count records")
    }

    private fun event(
        level: DiagnosticSeverity,
        operationId: String = "op-${level.name.lowercase()}",
    ): DbMigrationOutcome =
        DbMigrationOutcome(
            outcome = level.name.lowercase(),
            severity = level,
            migrationKind = "upgrade",
            targetVersion = 26,
            sourceVersion = 25,
            backupAvailable = true,
            operationId = operationId,
        )

    private class RecordingSink : DiagnosticSink {
        val content = StringBuilder()

        override suspend fun append(
            record: String,
            maxBytes: Long,
        ) {
            content.append(record).append('\n')
        }

        override suspend fun read(): String = content.toString()

        override suspend fun usedBytes(): Long = content.length.toLong()

        override suspend fun trim(maxBytes: Long) {
            if (content.length <= maxBytes) return
            val retained = content.toString().takeLast(maxBytes.toInt())
            content.clear()
            content.append(retained)
        }

        override suspend fun clear() {
            content.clear()
        }
    }
}
