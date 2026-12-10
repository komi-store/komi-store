package zed.rainxch.core.data.diagnostics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.local.DesktopAppDataPaths
import zed.rainxch.core.domain.diagnostics.DiagnosticLogRing
import zed.rainxch.core.domain.diagnostics.DiagnosticSink
import java.io.File

class JvmDiagnosticSink(
    private val file: File = File(DesktopAppDataPaths.appDataDir(), "diagnostics/events.jsonl"),
) : DiagnosticSink {
    private val mutex = Mutex()

    override suspend fun append(record: String) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                file.parentFile?.mkdirs()
                file.appendText(record + "\n")
                if (file.length() > MAX_BYTES) rotate()
            }
        }

    override suspend fun read(): String =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (!file.isFile) "" else file.readText()
            }
        }

    private fun rotate() {
        val content = file.readText()
        file.writeText(
            DiagnosticLogRing.trimOldest(
                content = content,
                maxBytes = MAX_BYTES.toInt(),
                targetBytes = TRIM_TARGET_BYTES,
            ),
        )
    }

    private companion object {
        const val MAX_BYTES = 2L * 1024L * 1024L
        const val TRIM_TARGET_BYTES = 1024 * 1024
    }
}
