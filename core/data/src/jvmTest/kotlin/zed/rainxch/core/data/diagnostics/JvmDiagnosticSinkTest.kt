package zed.rainxch.core.data.diagnostics

import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JvmDiagnosticSinkTest {
    @Test
    fun all_levels_share_one_log_file_and_clear_removes_legacy_lanes() =
        runBlocking {
            val dir = createTempDirectory("komi-diagnostics").toFile()
            try {
                val legacyLevel = File(dir, "debug.jsonl").apply { writeText("legacy level") }
                val legacyUnified = File(dir, "events.jsonl").apply { writeText("legacy unified") }
                val sink = JvmDiagnosticSink(dir)

                sink.append("""{"severity":"DEBUG","recordOrder":1}""", maxBytes = 1_024)
                sink.append("""{"severity":"ERROR","recordOrder":2}""", maxBytes = 1_024)

                assertEquals(1, dir.listFiles().orEmpty().count { it.name == "log.txt" })
                val content = sink.read()
                assertTrue(content.contains("\"severity\":\"DEBUG\""))
                assertTrue(content.contains("\"severity\":\"ERROR\""))

                sink.clear()

                assertFalse(File(dir, "log.txt").exists())
                assertFalse(legacyLevel.exists())
                assertFalse(legacyUnified.exists())
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun appends_trim_the_shared_file_under_one_budget() =
        runBlocking {
            val dir = createTempDirectory("komi-diagnostics-trim").toFile()
            try {
                val sink = JvmDiagnosticSink(dir)
                repeat(20) { index ->
                    sink.append(
                        """{"severity":"DEBUG","recordOrder":$index,"data":"${"x".repeat(80)}"}""",
                        maxBytes = 600,
                    )
                }
                assertTrue(File(dir, "log.txt").length() <= 600)
            } finally {
                dir.deleteRecursively()
            }
        }
}
