package zed.rainxch.core.domain.diagnostics

fun interface DiagnosticReporter {
    fun report(event: DiagnosticEvent)
}

object NoOpDiagnosticReporter : DiagnosticReporter {
    override fun report(event: DiagnosticEvent) = Unit
}
