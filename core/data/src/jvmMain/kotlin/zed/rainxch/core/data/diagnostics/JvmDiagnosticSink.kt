package zed.rainxch.core.data.diagnostics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.local.DesktopAppDataPaths
import zed.rainxch.core.domain.diagnostics.DiagnosticSink
import java.io.File

class JvmDiagnosticSink(
    private val file: File = File(DesktopAppDataPaths.appDataDir(), "diagnostics/events.jsonl"),
) : DiagnosticSink {
    private val mutex = Mutex()
    private val rotatedFile = File(file.path + ".1")

    override suspend fun append(record: String) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                file.parentFile?.mkdirs()
                val line = record + "\n"
                val lineBytes = line.encodeToByteArray().size
                if (file.isFile && file.length() > 0L && file.length() + lineBytes > MAX_BYTES) {
                    rotate()
                }
                file.appendText(line)
                if (file.length() > MAX_BYTES) rotate()
            }
        }

    override suspend fun read(): String =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val rotated = if (rotatedFile.isFile) rotatedFile.readText() else ""
                val active = if (!file.isFile) "" else file.readText()
                rotated + active
            }
        }

    override suspend fun flush() {
        withContext(Dispatchers.IO) {
            // append() writes synchronously under the same mutex; acquiring it drains any
            // in-flight record before the worker/receiver finishes.
            mutex.withLock { }
        }
    }

    private fun rotate() {
        if (!file.isFile) return
        if (rotatedFile.exists()) rotatedFile.delete()
        if (!file.renameTo(rotatedFile)) {
            rotatedFile.writeText(file.readText())
            file.writeText("")
        }
    }

    companion object {
        internal const val MAX_BYTES = 2L * 1024L * 1024L
    }
}
