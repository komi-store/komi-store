package zed.rainxch.core.data.diagnostics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.local.DesktopAppDataPaths
import zed.rainxch.core.domain.diagnostics.DiagnosticLogRing
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.DiagnosticSink
import java.io.File

class JvmDiagnosticSink(
    private val directory: File = File(DesktopAppDataPaths.appDataDir(), "diagnostics/v2"),
) : DiagnosticSink {
    private val mutex = Mutex()

    override suspend fun append(
        level: DiagnosticSeverity,
        record: String,
        maxBytes: Long,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val file = file(level)
            file.parentFile?.mkdirs()
            file.appendText(record + "\n")
            trimLocked(file, maxBytes)
        }
    }

    override suspend fun read(level: DiagnosticSeverity): String =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                file(level).takeIf { it.isFile }?.readText().orEmpty()
            }
        }

    override suspend fun usedBytes(level: DiagnosticSeverity): Long =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                file(level).takeIf { it.isFile }?.length() ?: 0L
            }
        }

    override suspend fun trim(
        level: DiagnosticSeverity,
        maxBytes: Long,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            trimLocked(file(level), maxBytes)
        }
    }

    override suspend fun clear() =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                DiagnosticSeverity.entries.forEach { file(it).delete() }
                File(directory.parentFile, "events.jsonl").delete()
                Unit
            }
        }

    private fun trimLocked(
        file: File,
        maxBytes: Long,
    ) {
        if (maxBytes <= 0 || maxBytes > Int.MAX_VALUE || !file.isFile) return
        if (file.length() <= maxBytes) return
        val content = file.readText()
        file.writeText(
            DiagnosticLogRing.trimOldest(
                content = content,
                maxBytes = maxBytes.toInt(),
                targetBytes = (maxBytes * 3 / 4).toInt(),
            ),
        )
    }

    private fun file(level: DiagnosticSeverity): File = File(directory, "${level.name.lowercase()}.jsonl")
}
