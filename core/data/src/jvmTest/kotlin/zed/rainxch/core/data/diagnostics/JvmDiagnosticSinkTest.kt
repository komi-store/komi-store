package zed.rainxch.core.data.diagnostics

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.domain.diagnostics.DbMigrationOutcome
import zed.rainxch.core.domain.diagnostics.DiagnosticRecorder
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JvmDiagnosticSinkTest {
    @Test
    fun default_warn_capture_persists_scheduling_fallback_info_but_filters_regular_info() =
        runBlocking {
            val directory = Files.createTempDirectory("jvm-diagnostic-info-always").toFile()
            try {
                val file = File(directory, "events.jsonl")
                val sink = JvmDiagnosticSink(file)
                val recorder =
                    DiagnosticRecorder(
                        sink = sink,
                        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                    )
                recorder.report(
                    SchedulingFallbackEvent(
                        fallbackKind = "InfoLifecycle",
                        severity = DiagnosticSeverity.INFO,
                        stage = "test-stage",
                    ),
                )
                recorder.report(
                    DbMigrationOutcome(
                        outcome = "info",
                        severity = DiagnosticSeverity.INFO,
                        migrationKind = "upgrade",
                        targetVersion = 2,
                        sourceVersion = 1,
                        backupAvailable = true,
                        operationId = "op-info",
                    ),
                )
                recorder.flush()

                val raw = file.readText()
                assertTrue(raw.contains("\"severity\":\"INFO\""))
                assertTrue(raw.contains("\"fallbackKind\":\"InfoLifecycle\""))
                assertFalse(raw.contains("\"event\":\"db.migrationOutcome\""))
                assertEquals(1, raw.lines().filter { it.isNotBlank() }.size)
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun oversized_log_rotates_to_dot_one_and_keeps_both_files_bounded() =
        runBlocking {
            val directory = Files.createTempDirectory("jvm-diagnostic-sink").toFile()
            try {
                val file = File(directory, "diagnostics/events.jsonl")
                val sink = JvmDiagnosticSink(file)
                val chunk = "x".repeat(100_000)
                repeat(25) { sink.append(chunk) }

                val rotated = File(file.path + ".1")
                assertTrue(rotated.isFile, "rotating sink must keep a .1 backup")
                assertTrue(file.length() <= JvmDiagnosticSink.MAX_BYTES)
                assertTrue(rotated.length() <= JvmDiagnosticSink.MAX_BYTES)
                val combined = sink.read()
                assertTrue(combined.contains(chunk))
                assertTrue(combined.lines().filter { it.isNotBlank() }.size >= 25)
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun flush_waits_for_inflight_append() =
        runBlocking {
            val directory = Files.createTempDirectory("jvm-diagnostic-sink-flush").toFile()
            try {
                val file = File(directory, "events.jsonl")
                val sink = JvmDiagnosticSink(file)
                sink.append("line")
                sink.flush()
                assertEquals("line\n", file.readText())
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun credentials_and_secret_query_values_never_reach_disk_in_plaintext() =
        runBlocking {
            val directory = Files.createTempDirectory("jvm-diagnostic-redaction").toFile()
            try {
                val file = File(directory, "events.jsonl")
                val sink = JvmDiagnosticSink(file)
                val recorder =
                    DiagnosticRecorder(
                        sink = sink,
                        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                    )
                recorder.report(
                    SchedulingFallbackEvent(
                        fallbackKind = "TestSecret",
                        severity = DiagnosticSeverity.WARN,
                        extraData =
                            mapOf(
                                "mirrorTemplate" to
                                    "https://user:hunter2@mirror.example/path?token=secret-token&page=2",
                                "authorization" to "Bearer secret-proxy-pass",
                            ),
                    ),
                )
                recorder.flush()

                val raw = file.readText()
                assertFalse(raw.contains("hunter2"))
                assertFalse(raw.contains("secret-token"))
                assertFalse(raw.contains("secret-proxy-pass"))
                assertTrue(raw.contains("[REDACTED]"))
            } finally {
                directory.deleteRecursively()
            }
        }
}
