package zed.rainxch.core.domain.diagnostics

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticRecorderTest {
    @Test
    fun default_capture_records_warn_and_error_only() =
        runBlocking {
            val sink = RecordingSink()
            val recorder = DiagnosticRecorder(sink, CoroutineScope(Dispatchers.Unconfined))

            recorder.report(event(severity = DiagnosticSeverity.INFO, outcome = "info"))
            recorder.report(event(severity = DiagnosticSeverity.WARN, outcome = "warn"))
            recorder.report(event(severity = DiagnosticSeverity.ERROR, outcome = "error"))

            val export = recorder.buildExport()
            assertEquals(
                2,
                export.records
                    .lines()
                    .filter { it.isNotBlank() }
                    .size,
            )
            assertFalse(export.records.contains("\"outcome\":\"info\""))
            assertTrue(export.records.contains("\"outcome\":\"warn\""))
            assertTrue(export.records.contains("\"outcome\":\"error\""))
        }

    @Test
    fun temporary_capture_expires_back_to_warn() =
        runBlocking {
            var now = 1_000L
            val sink = RecordingSink()
            val recorder =
                DiagnosticRecorder(
                    sink = sink,
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    now = { now },
                )
            recorder.setTemporaryLevel(DiagnosticSeverity.INFO, durationMs = 100)
            recorder.report(event(severity = DiagnosticSeverity.INFO, outcome = "captured"))

            now += 101
            recorder.report(event(severity = DiagnosticSeverity.INFO, outcome = "expired"))

            val export = recorder.buildExport()
            assertEquals(DiagnosticSeverity.WARN, export.captureLevel)
            assertTrue(export.records.contains("\"outcome\":\"captured\""))
            assertFalse(export.records.contains("\"outcome\":\"expired\""))
        }

    @Test
    fun redacts_and_serializes_typed_event_envelope() =
        runBlocking {
            val sink = RecordingSink()
            val recorder = DiagnosticRecorder(sink, CoroutineScope(Dispatchers.Unconfined))

            recorder.report(
                event(
                    severity = DiagnosticSeverity.WARN,
                    outcome = "warn",
                    reasonCode = "token=secret",
                ),
            )

            val export = recorder.buildExport()
            assertTrue(export.records.contains("\"schemaVersion\":1"))
            assertTrue(export.records.contains("\"event\":\"db.migrationOutcome\""))
            assertTrue(export.records.contains("[REDACTED]"))
            assertFalse(export.records.contains("secret"))
        }

    @Test
    fun flush_waits_until_all_previously_queued_events_reach_the_sink() =
        runBlocking {
            val sink = SlowSink()
            val recorder =
                DiagnosticRecorder(
                    sink = sink,
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                )
            repeat(5) { index ->
                recorder.report(event(severity = DiagnosticSeverity.WARN, outcome = "event-$index"))
            }

            recorder.flush()

            assertEquals(5, sink.records.size)
            assertEquals(1, sink.flushCalls)
            assertTrue(sink.records.last().contains("\"outcome\":\"event-4\""))
        }

    private fun event(
        severity: DiagnosticSeverity,
        outcome: String,
        reasonCode: String? = null,
    ): DbMigrationOutcome =
        DbMigrationOutcome(
            outcome = outcome,
            severity = severity,
            migrationKind = "upgrade",
            targetVersion = 26,
            sourceVersion = 25,
            backupAvailable = true,
            operationId = "op-1",
            reasonCode = reasonCode,
        )

    private class RecordingSink : DiagnosticSink {
        private val records = mutableListOf<String>()

        override suspend fun append(record: String) {
            records += record
        }

        override suspend fun read(): String = records.joinToString("\n")
    }

    private class SlowSink : DiagnosticSink {
        val records = mutableListOf<String>()
        var flushCalls = 0

        override suspend fun append(record: String) {
            delay(15L)
            records += record
        }

        override suspend fun read(): String = records.joinToString("\n")

        override suspend fun flush() {
            flushCalls += 1
        }
    }
}
