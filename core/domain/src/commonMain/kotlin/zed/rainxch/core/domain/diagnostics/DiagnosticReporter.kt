package zed.rainxch.core.domain.diagnostics

import kotlinx.coroutines.flow.StateFlow

fun interface DiagnosticReporter {
    fun report(event: DiagnosticEvent)

    // Drains all events already reported to this reporter. Workers/receivers call this before
    // returning so an asynchronous recorder queue cannot lose its final events on process death.
    suspend fun flush() {}
}

interface DiagnosticCaptureController {
    val level: StateFlow<DiagnosticSeverity>

    fun setTemporaryLevel(
        level: DiagnosticSeverity,
        durationMs: Long,
    )
}

object NoOpDiagnosticReporter : DiagnosticReporter {
    override fun report(event: DiagnosticEvent) = Unit
}

object NoOpDiagnosticCaptureController : DiagnosticCaptureController {
    override val level: StateFlow<DiagnosticSeverity> = kotlinx.coroutines.flow.MutableStateFlow(DiagnosticSeverity.WARN)

    override fun setTemporaryLevel(
        level: DiagnosticSeverity,
        durationMs: Long,
    ) = Unit
}
