package zed.rainxch.core.domain.diagnostics

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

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

    @Test
    fun wire_jsonl_roundtrips_escaped_quotes_backslashes_newlines_and_all_15_keys() =
        runBlocking {
            val sink = RecordingSink()
            val recorder = DiagnosticRecorder(sink, CoroutineScope(Dispatchers.Unconfined))
            val richEvent =
                object : DiagnosticEvent {
                    override val eventName: String = "custom.escaped"
                    override val severity: DiagnosticSeverity = DiagnosticSeverity.WARN
                    override val component: DiagnosticComponent = DiagnosticComponent.UPDATE
                    override val outcome: String = "failed"
                    override val operationId: String = "op-\"quoted\"\\path"
                    override val parentOperationId: String = "parent-1"
                    override val stage: String = "line1\nline2"
                    override val attemptId: String = "attempt-7"
                    override val reasonCode: String = "err\\quote\"nl\nend"
                    override val data: Map<String, String> =
                        mapOf(
                            "detail" to "say \"hi\"\\C:\\temp\nnext",
                            "extra" to "value",
                        )
                }

            recorder.report(richEvent)
            recorder.flush()

            val line = sink.content.lines().single { it.isNotBlank() }
            val jsonObj = Json.parseToJsonElement(line).jsonObject
            val expectedKeys =
                setOf(
                    "schemaVersion",
                    "event",
                    "severity",
                    "component",
                    "outcome",
                    "reasonCode",
                    "operationId",
                    "parentOperationId",
                    "stage",
                    "attemptId",
                    "processSessionId",
                    "sequence",
                    "recordOrder",
                    "timestamp",
                    "data",
                )
            assertEquals(expectedKeys, jsonObj.keys)
            assertEquals("custom.escaped", jsonObj["event"]?.jsonPrimitive?.content)
            assertEquals(
                "say \"hi\"\\C:\\temp\nnext",
                jsonObj["data"]
                    ?.jsonObject
                    ?.get("detail")
                    ?.jsonPrimitive
                    ?.content,
            )

            val page = recorder.query(DiagnosticFilter(operationId = richEvent.operationId, eventName = "custom.escaped"))
            assertEquals(1, page.records.size)
            assertEquals("custom.escaped", page.records.single().eventName)
            assertEquals(richEvent.operationId, page.records.single().operationId)
        }

    @Test
    fun query_filters_by_closed_timestamp_window_with_record_order_fallback() =
        runBlocking {
            val sink = RecordingSink()
            val t1 = Instant.parse("2026-10-01T10:00:00Z").toEpochMilliseconds()
            val t2 = Instant.parse("2026-10-01T10:05:00Z").toEpochMilliseconds()
            val t3 = Instant.parse("2026-10-01T10:10:00Z").toEpochMilliseconds()
            val t4 = Instant.parse("2026-10-01T10:15:00Z").toEpochMilliseconds()

            sink.content.appendLine(rawWireLine(op = "before", order = t1 * 1_000L, ts = "2026-10-01T10:00:00Z"))
            sink.content.appendLine(rawWireLine(op = "start-edge", order = t2 * 1_000L, ts = "2026-10-01T10:05:00Z"))
            sink.content.appendLine(rawWireLine(op = "fallback-order", order = (t2 + 60_000L) * 1_000L, ts = "invalid-ts"))
            sink.content.appendLine(rawWireLine(op = "end-edge", order = t3 * 1_000L, ts = "2026-10-01T10:10:00Z"))
            sink.content.appendLine(rawWireLine(op = "after", order = t4 * 1_000L, ts = "2026-10-01T10:15:00Z"))

            val recorder = DiagnosticRecorder(sink, CoroutineScope(Dispatchers.Unconfined))
            val page = recorder.query(DiagnosticFilter(sinceEpochMs = t2, untilEpochMs = t3))

            assertEquals(
                listOf("end-edge", "fallback-order", "start-edge"),
                page.records.map { it.operationId },
            )
        }

    @Test
    fun the_next_page_continues_after_the_last_record_when_new_ones_arrive() =
        runBlocking {
            val sink = RecordingSink()
            val recorder = DiagnosticRecorder(sink, CoroutineScope(Dispatchers.Unconfined))
            (1L..5L).forEach { order -> sink.content.appendLine(rawWireLine(op = "op-$order", order = order, ts = "invalid-ts")) }

            val first = recorder.query(DiagnosticFilter(), limit = 2)
            sink.content.appendLine(rawWireLine(op = "op-6", order = 6L, ts = "invalid-ts"))
            val second = recorder.query(DiagnosticFilter(), cursor = first.nextCursor, limit = 2)
            val third = recorder.query(DiagnosticFilter(), cursor = second.nextCursor, limit = 2)

            assertEquals(listOf(5L, 4L), first.records.map { it.recordOrder })
            assertEquals(listOf(3L, 2L), second.records.map { it.recordOrder })
            assertEquals(listOf(1L), third.records.map { it.recordOrder })
            assertFalse(third.hasMore)
            assertNull(third.nextCursor)
        }

    @Test
    fun reading_the_log_never_runs_on_the_calling_thread() =
        runBlocking {
            val caller = Thread.currentThread()
            val sink = RecordingSink()
            sink.content.appendLine(rawWireLine(op = "op-1", order = 1L, ts = "invalid-ts"))
            val recorder = DiagnosticRecorder(sink, CoroutineScope(Dispatchers.Unconfined))

            assertEquals(1, recorder.query(DiagnosticFilter()).records.size)
            assertNotEquals(caller, sink.lastReader)

            sink.lastReader = null
            assertTrue(recorder.prepareExport(DiagnosticExportScope.ALL_RETAINED).content.contains("op-1"))
            assertNotNull(sink.lastReader)
            assertNotEquals(caller, sink.lastReader)
        }

    private fun rawWireLine(
        op: String,
        order: Long,
        ts: String,
    ): String =
        """{"schemaVersion":1,"event":"db.migrationOutcome","severity":"INFO","component":"db","outcome":"ok",""" +
            """"operationId":"$op","processSessionId":"s1","sequence":$order,"recordOrder":$order,""" +
            """"timestamp":"$ts","data":{}}"""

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

        @Volatile var lastReader: Thread? = null

        override suspend fun append(
            record: String,
            maxBytes: Long,
        ) {
            content.append(record).append('\n')
        }

        override suspend fun read(): String {
            lastReader = Thread.currentThread()
            return content.toString()
        }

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
