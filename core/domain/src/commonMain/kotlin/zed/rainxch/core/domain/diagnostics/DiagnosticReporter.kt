package zed.rainxch.core.domain.diagnostics

fun interface DiagnosticReporter {
    fun report(event: DiagnosticEvent)

    // Drains all events already reported to this reporter. Workers/receivers call this before
    // returning so an asynchronous recorder queue cannot lose its final events on process death.
    suspend fun flush() {}
}

object NoOpDiagnosticReporter : DiagnosticReporter {
    override fun report(event: DiagnosticEvent) = Unit
}
