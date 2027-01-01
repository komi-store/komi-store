package zed.rainxch.githubstore.app.diagnostics

import android.content.Context
import co.touchlab.kermit.Logger
import java.io.File
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

// Every run is logged: the log never leaves the device unless shared, and the run that crashed is
// the one worth sharing. Each start appends a session header; the writer trims the file at 2 MB.
object DiagnosticSession {
    private val timestampFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX")

    @Volatile
    private var writer: KermitDiagnosticLogWriter? = null

    fun install(context: Context) {
        if (writer != null) return
        writer =
            KermitDiagnosticLogWriter(logFile = File(context.filesDir, SESSION_LOG_PATH)).also {
                it.startSession("=== diagnostic session ${OffsetDateTime.now().format(timestampFormat)} ===")
                Logger.addLogWriter(it)
            }
    }

    fun readLog(): String = writer?.read().orEmpty()

    fun clearLog() {
        writer?.clear()
    }

    private const val SESSION_LOG_PATH = "diagnostics/app.log"
}
