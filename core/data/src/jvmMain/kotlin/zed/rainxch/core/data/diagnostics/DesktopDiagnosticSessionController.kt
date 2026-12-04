package zed.rainxch.core.data.diagnostics

import zed.rainxch.core.domain.diagnostics.DiagnosticRecorder
import zed.rainxch.core.domain.diagnostics.DiagnosticSessionController
import zed.rainxch.core.domain.system.AppVersionInfo
import zed.rainxch.core.domain.system.DesktopOs
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

class DesktopDiagnosticSessionController(
    private val recorder: DiagnosticRecorder,
    private val appVersionInfo: AppVersionInfo,
) : DiagnosticSessionController {
    override suspend fun buildShareBundle(): String? {
        val export = recorder.buildExport()
        if (export.records.isBlank()) return null
        return buildString {
            appendLine("Komi Store diagnostic bundle")
            appendLine("generated: ${OffsetDateTime.now().format(TIMESTAMP_FORMAT)}")
            appendLine("app: Komi Store ${appVersionInfo.versionName}")
            appendLine("platform: Desktop ${DesktopOs.rawName} ${DesktopOs.version}")
            appendLine("captureLevel: ${export.captureLevel.name}")
            appendLine("droppedEvents: ${export.droppedEvents}")
            appendLine("writeFailures: ${export.writeFailures}")
            appendLine()
            append(export.records)
        }
    }

    private companion object {
        val TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX")
    }
}
