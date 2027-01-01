package zed.rainxch.githubstore.app.diagnostics

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.services.CrashLogs
import zed.rainxch.core.domain.diagnostics.DiagnosticExportScope
import zed.rainxch.core.domain.diagnostics.DiagnosticLogRedactor
import zed.rainxch.core.domain.diagnostics.DiagnosticRecorder
import zed.rainxch.core.domain.diagnostics.DiagnosticSessionController
import zed.rainxch.core.domain.system.AppVersionInfo
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

internal class AndroidDiagnosticSessionController(
    private val context: Context,
    private val recorder: DiagnosticRecorder,
    private val appVersionInfo: AppVersionInfo,
) : DiagnosticSessionController {
    override suspend fun buildShareBundle(): String? = withContext(Dispatchers.IO) { buildBundle() }

    override suspend fun clearSessionLogs() =
        withContext(Dispatchers.IO) {
            DiagnosticSession.clearLog()
            CrashLogs.clear(context)
        }

    private suspend fun buildBundle(): String? {
        val export = recorder.prepareExport(DiagnosticExportScope.ALL_RETAINED)
        val appLog = DiagnosticSession.readLog()
        val crashReport = CrashLogs.latest(context)
        if (export.content.isBlank() && appLog.isBlank() && crashReport == null) return null
        val status = recorder.status.value
        return buildString {
            appendLine("Komi Store diagnostic bundle")
            appendLine("generated: ${OffsetDateTime.now().format(TIMESTAMP_FORMAT)}")
            appendLine("app: Komi Store ${appVersionInfo.versionName}")
            appendLine("package: zed.rainxch.githubstore")
            appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("os: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("capacityMiB: ${export.capacity.displayMiB()}")
            appendLine("levelCounts: ${export.levelCounts}")
            appendLine("droppedEvents: ${status.levels.values.sumOf { it.droppedEvents }}")
            appendLine("writeFailures: ${status.levels.values.sumOf { it.writeFailures }}")
            appendLine()
            appendLine(export.content)
            appendLine()
            appendLine("=== app.log ===")
            appendLine(appLog)
            if (crashReport != null) {
                appendLine()
                appendLine("=== ${crashReport.name} ===")
                appendLine(DiagnosticLogRedactor.redact(crashReport.readText()))
            }
        }
    }

    private companion object {
        val TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX")
    }
}
