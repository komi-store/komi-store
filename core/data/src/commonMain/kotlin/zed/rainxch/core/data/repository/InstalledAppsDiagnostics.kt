package zed.rainxch.core.data.repository

import zed.rainxch.core.domain.diagnostics.DbWriteOutcome
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import kotlin.random.Random

internal fun newDiagnosticOperationId(): String = Random.nextLong().toULong().toString(HEX_RADIX)

internal fun reportDbWrite(
    reporter: DiagnosticReporter,
    operationId: String,
    stage: String,
    writeKind: String,
    affectedRows: Int,
) {
    reporter.report(
        DbWriteOutcome(
            outcome = if (affectedRows > 0) "committed" else "noWrite",
            severity = DiagnosticSeverity.INFO,
            writeKind = writeKind,
            commitStatus = if (affectedRows > 0) "committed" else "noWrite",
            operationId = operationId,
            affectedRows = affectedRows.toLong(),
            stage = stage,
        ),
    )
}

private const val HEX_RADIX = 16
