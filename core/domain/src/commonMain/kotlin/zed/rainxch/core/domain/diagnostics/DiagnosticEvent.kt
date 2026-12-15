package zed.rainxch.core.domain.diagnostics

@Suppress("MagicNumber")
enum class DiagnosticSeverity(
    val rank: Int,
) {
    DEBUG(0),
    INFO(1),
    WARN(2),
    ERROR(3),
}

enum class DiagnosticComponent(
    val wireName: String,
) {
    DB("db"),
    UPDATE("update"),
    UI("ui"),
}

interface DiagnosticEvent {
    val eventName: String
    val severity: DiagnosticSeverity

    // Lifecycle/transition events may opt out of the severity capture threshold so their INFO
    // nodes are still persisted at the default WARN capture level.
    val alwaysRecord: Boolean get() = false
    val component: DiagnosticComponent
    val outcome: String
    val operationId: String?
    val parentOperationId: String?
    val stage: String?
    val attemptId: String?
    val reasonCode: String?
    val data: Map<String, String>
}

data class DbMigrationOutcome(
    override val outcome: String,
    override val severity: DiagnosticSeverity,
    val migrationKind: String,
    val targetVersion: Int,
    val sourceVersion: Int?,
    val backupAvailable: Boolean,
    val copiedTables: Int? = null,
    val skippedTables: Int? = null,
    val droppedTables: Int? = null,
    override val operationId: String,
    override val reasonCode: String? = null,
) : DiagnosticEvent {
    override val eventName: String = "db.migrationOutcome"
    override val component: DiagnosticComponent = DiagnosticComponent.DB
    override val parentOperationId: String? = null
    override val stage: String? = null
    override val attemptId: String? = null
    override val data: Map<String, String> =
        buildMap {
            put("migrationKind", migrationKind)
            put("targetVersion", targetVersion.toString())
            sourceVersion?.let { put("sourceVersion", it.toString()) }
            put("backupAvailable", backupAvailable.toString())
            copiedTables?.let { put("copiedTables", it.toString()) }
            skippedTables?.let { put("skippedTables", it.toString()) }
            droppedTables?.let { put("droppedTables", it.toString()) }
        }
}

data class DbWriteOutcome(
    override val outcome: String,
    override val severity: DiagnosticSeverity,
    val writeKind: String,
    val commitStatus: String,
    override val operationId: String,
    override val reasonCode: String? = null,
    val affectedRows: Long? = null,
    val updateFlagBefore: Boolean? = null,
    val updateFlagAfter: Boolean? = null,
    val fenceAdvanced: Boolean? = null,
    override val stage: String? = null,
    override val attemptId: String? = null,
) : DiagnosticEvent {
    override val eventName: String = "db.writeOutcome"
    override val component: DiagnosticComponent = DiagnosticComponent.DB
    override val parentOperationId: String? = null
    override val data: Map<String, String> =
        buildMap {
            put("writeKind", writeKind)
            put("commitStatus", commitStatus)
            affectedRows?.let { put("affectedRows", it.toString()) }
            updateFlagBefore?.let { put("updateFlagBefore", it.toString()) }
            updateFlagAfter?.let { put("updateFlagAfter", it.toString()) }
            fenceAdvanced?.let { put("fenceAdvanced", it.toString()) }
        }
}

data class UpdateDecision(
    override val outcome: String,
    override val severity: DiagnosticSeverity,
    val decisionKind: String,
    val evidenceCategory: String,
    val comparisonResult: String,
    override val operationId: String,
    override val stage: String? = null,
    override val attemptId: String? = null,
    override val reasonCode: String? = null,
) : DiagnosticEvent {
    override val eventName: String = "update.decision"
    override val component: DiagnosticComponent = DiagnosticComponent.UPDATE
    override val parentOperationId: String? = null
    override val data: Map<String, String> =
        buildMap {
            put("decisionKind", decisionKind)
            put("evidenceCategory", evidenceCategory)
            put("comparisonResult", comparisonResult)
        }
}

data class UpdateApplyOutcome(
    override val outcome: String,
    override val severity: DiagnosticSeverity,
    val applyKind: String,
    val writeStatus: String,
    override val operationId: String,
    override val stage: String? = null,
    override val attemptId: String? = null,
    override val reasonCode: String? = null,
) : DiagnosticEvent {
    override val eventName: String = "update.applyOutcome"
    override val component: DiagnosticComponent = DiagnosticComponent.UPDATE
    override val parentOperationId: String? = null
    override val data: Map<String, String> =
        buildMap {
            put("applyKind", applyKind)
            put("writeStatus", writeStatus)
        }
}

data class UiUpdateIndicator(
    override val outcome: String,
    val surface: String,
    val source: String,
    val checkState: String,
    override val operationId: String?,
    override val reasonCode: String? = null,
) : DiagnosticEvent {
    override val eventName: String = "ui.updateIndicator"
    override val severity: DiagnosticSeverity = DiagnosticSeverity.INFO
    override val component: DiagnosticComponent = DiagnosticComponent.UI
    override val parentOperationId: String? = null
    override val stage: String? = null
    override val attemptId: String? = null
    override val data: Map<String, String> =
        buildMap {
            put("surface", surface)
            put("source", source)
            put("checkState", checkState)
        }
}
