package zed.rainxch.core.domain.diagnostics

import kotlinx.coroutines.flow.StateFlow

data class DiagnosticFilter(
    val levels: Set<DiagnosticSeverity> = DiagnosticSeverity.entries.toSet(),
    val component: String? = null,
    val eventName: String? = null,
    val operationId: String? = null,
    val sinceEpochMs: Long? = null,
    val untilEpochMs: Long? = null,
)

data class DiagnosticRecord(
    val level: DiagnosticSeverity,
    val recordOrder: Long,
    val line: String,
    val timestamp: String?,
    val eventName: String?,
    val operationId: String?,
)

data class DiagnosticPage(
    val records: List<DiagnosticRecord>,
    val nextCursor: String?,
    val hasMore: Boolean,
)

data class DiagnosticLevelStatus(
    val usedBytes: Long,
    val budgetBytes: Long,
    val droppedEvents: Long,
    val writeFailures: Long,
)

data class DiagnosticStatus(
    val capacity: DiagnosticCapacity,
    val levels: Map<DiagnosticSeverity, DiagnosticLevelStatus>,
    val historyGeneration: Long,
)

enum class DiagnosticExportScope {
    CURRENT_RESULTS,
    ALL_RETAINED,
}

data class DiagnosticExport(
    val content: String,
    val scope: DiagnosticExportScope,
    val levelCounts: Map<DiagnosticSeverity, Int>,
    val capacity: DiagnosticCapacity,
)

interface DiagnosticManagement {
    val status: StateFlow<DiagnosticStatus>

    suspend fun query(
        filter: DiagnosticFilter,
        cursor: String? = null,
        limit: Int = DEFAULT_PAGE_SIZE,
    ): DiagnosticPage

    suspend fun setRetentionCapacity(capacity: DiagnosticCapacity): Boolean

    suspend fun clearHistory(): Boolean

    suspend fun prepareExport(
        scope: DiagnosticExportScope,
        filter: DiagnosticFilter = DiagnosticFilter(),
    ): DiagnosticExport

    companion object {
        const val DEFAULT_PAGE_SIZE = 50
        const val MAX_PAGE_SIZE = 100
    }
}
