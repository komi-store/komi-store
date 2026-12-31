package zed.rainxch.core.data.local.db.compat

import androidx.room.execSQL
import androidx.room.useWriterConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.logging.KermitLogger
import zed.rainxch.core.domain.diagnostics.DbMigrationOutcome
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.system.DatabaseRecoverySource
import kotlin.random.Random

@Suppress("TooGenericExceptionCaught", "TooManyFunctions")
internal class DatabaseBootstrap(
    private val scope: CoroutineScope,
    private val databasePath: () -> String,
    private val conversion: DatabaseConversion,
    private val openDatabase: (String) -> AppDatabase,
    private val openTemporary: () -> AppDatabase,
    private val notices: RecoveryNoticeStore,
    private val beforePrepare: () -> Unit = {},
    private val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
) : DatabaseRecoverySource {
    private val logger = KermitLogger.withTag("DatabaseBootstrap")
    private val _state = MutableStateFlow<DatabaseGateState>(DatabaseGateState.Preparing)
    val state: StateFlow<DatabaseGateState> = _state.asStateFlow()
    private val _recovery = MutableStateFlow<DatabaseConversionResult?>(null)
    val recovery: StateFlow<DatabaseConversionResult?> = _recovery.asStateFlow()
    private val _recoveryNotice = MutableStateFlow<DatabaseRecoverySource.Notice?>(null)
    override val recoveryNotice: StateFlow<DatabaseRecoverySource.Notice?> = _recoveryNotice.asStateFlow()

    private val database: Deferred<AppDatabase> =
        scope.async(start = CoroutineStart.LAZY) {
            beforePrepare()
            val path = databasePath()
            val operationId = Random.nextLong().toHexString()
            var conversionResult: DatabaseConversionResult? = null
            var reported = false
            try {
                val converted = conversion.convert(path)
                conversionResult = converted
                log(converted)
                if (converted.isRecovery()) recordRecovery(path, converted)
                val database =
                    try {
                        openWithRetry(path)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (failure.isStorageFailure()) throw failure
                        val recovery = conversion.recoverAfterOpenFailure(path)
                        if (recovery is DatabaseConversionResult.NoConversion) {
                            reportMigration(converted, operationId, opened = false)
                            reported = true
                            throw failure
                        }
                        conversionResult = recovery
                        log(recovery)
                        if (recovery.isRecovery()) recordRecovery(path, recovery)
                        openAndVerify(path)
                    }
                if (!reported) {
                    reportMigration(conversionResult, operationId, opened = true)
                    reported = true
                }
                _state.value = DatabaseGateState.Ready(database)
                if (_recoveryNotice.value == null) _recoveryNotice.value = notices.load(path)
                database
            } catch (failure: DatabaseConversionBlockedException) {
                if (!reported) {
                    reportBlockedMigration(failure, operationId)
                    reported = true
                }
                _state.value = DatabaseGateState.Recoverable(failure)
                startTemporarySession(failure, failure.backupPath)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!reported) {
                    reportFailedMigration(failure, operationId)
                    reported = true
                }
                _state.value = DatabaseGateState.Blocked(failure)
                startTemporarySession(failure, backupPath = null)
            }
        }

    // The conversion runs on the supplied startup scope, never on the calling thread. Callers that
    // can suspend use open(); the synchronous Koin provider uses openBlocking().
    suspend fun open(): AppDatabase {
        database.start()
        return database.await()
    }

    fun openBlocking(): AppDatabase = runBlocking { open() }

    fun consumeRecovery(): DatabaseConversionResult? {
        val result = _recovery.value ?: return null
        _recovery.value = null
        return result
    }

    override fun consumeRecoveryNotice(): DatabaseRecoverySource.Notice? {
        val notice = _recoveryNotice.value ?: return null
        _recoveryNotice.value = null
        if (notice.outcome != DatabaseRecoverySource.Outcome.UNAVAILABLE) {
            scope.launch { notices.clear(databasePath()) }
        }
        return notice
    }

    // One failed open can be a passing problem, so a healthy database gets a second try before any recovery.
    private suspend fun openWithRetry(path: String): AppDatabase =
        try {
            openAndVerify(path)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn("Opening the database failed; trying once more", failure)
            openAndVerify(path)
        }

    // Every repository needs a database, and the stored one must stay as it is until it can be read again.
    private fun startTemporarySession(
        failure: Exception,
        backupPath: String?,
    ): AppDatabase {
        logger.error("The stored database cannot be used; this session runs on a temporary one", failure)
        _recoveryNotice.value = DatabaseRecoverySource.Notice(DatabaseRecoverySource.Outcome.UNAVAILABLE, backupPath)
        return openTemporary()
    }

    private suspend fun openAndVerify(path: String): AppDatabase {
        val db = openDatabase(path)
        try {
            // Room opens a file it cannot write without a word, and the first write would then crash the app.
            // Setting the version it already has is a real write that changes nothing.
            db.useWriterConnection { it.execSQL("PRAGMA user_version = ${DatabaseSchema.CURRENT.version}") }
            return db
        } catch (failure: Exception) {
            val _ = runCatching { db.close() }
            throw failure
        }
    }

    private fun recordRecovery(
        path: String,
        result: DatabaseConversionResult,
    ) {
        val notice = result.toNotice()
        _recovery.value = result
        _recoveryNotice.value = notice
        notices.save(path, notice)
    }

    private fun DatabaseConversionResult.isRecovery(): Boolean =
        this is DatabaseConversionResult.SalvagedFromNewer || this is DatabaseConversionResult.Recreated

    private fun DatabaseConversionResult.toNotice(): DatabaseRecoverySource.Notice =
        when (this) {
            is DatabaseConversionResult.SalvagedFromNewer -> {
                val libraryTables = DatabaseSchema.CURRENT.contract.required.keys
                val outcome =
                    when {
                        copiedTables.none { it in libraryTables } -> DatabaseRecoverySource.Outcome.STARTED_EMPTY
                        skippedTables.any { it in libraryTables } -> DatabaseRecoverySource.Outcome.PARTLY_RESTORED
                        else -> DatabaseRecoverySource.Outcome.RESTORED
                    }
                DatabaseRecoverySource.Notice(outcome, backupPath)
            }

            is DatabaseConversionResult.Recreated -> {
                DatabaseRecoverySource.Notice(DatabaseRecoverySource.Outcome.STARTED_EMPTY, backupPath)
            }

            is DatabaseConversionResult.BackedUpForUpgrade,
            is DatabaseConversionResult.NoConversion,
            -> {
                error("Only a recovery result can become a notice")
            }
        }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private fun reportMigration(
        result: DatabaseConversionResult?,
        operationId: String,
        opened: Boolean,
    ) {
        if (result == null || result is DatabaseConversionResult.NoConversion) return
        when (result) {
            is DatabaseConversionResult.BackedUpForUpgrade -> {
                reporter.report(
                    DbMigrationOutcome(
                        outcome = if (opened) "upgraded" else "failed",
                        severity = if (opened) DiagnosticSeverity.INFO else DiagnosticSeverity.ERROR,
                        migrationKind = "upgrade",
                        targetVersion = DatabaseSchema.CURRENT.version,
                        sourceVersion = result.sourceVersion,
                        backupAvailable = true,
                        operationId = operationId,
                        reasonCode = if (opened) null else "openFailed",
                    ),
                )
            }

            is DatabaseConversionResult.SalvagedFromNewer -> {
                reporter.report(
                    DbMigrationOutcome(
                        outcome = if (opened) "salvaged" else "failed",
                        severity = if (opened) DiagnosticSeverity.WARN else DiagnosticSeverity.ERROR,
                        migrationKind = "salvage",
                        targetVersion = DatabaseSchema.CURRENT.version,
                        sourceVersion = result.sourceVersion,
                        backupAvailable = true,
                        copiedTables = result.copiedTables.size,
                        skippedTables = result.skippedTables.size,
                        droppedTables = result.droppedTables.size,
                        operationId = operationId,
                        reasonCode = if (opened) null else "openFailed",
                    ),
                )
            }

            is DatabaseConversionResult.Recreated -> {
                reporter.report(
                    DbMigrationOutcome(
                        outcome = if (opened) "recreated" else "failed",
                        severity = if (opened) DiagnosticSeverity.WARN else DiagnosticSeverity.ERROR,
                        migrationKind = "recreate",
                        targetVersion = DatabaseSchema.CURRENT.version,
                        sourceVersion = result.sourceVersion,
                        backupAvailable = true,
                        operationId = operationId,
                        reasonCode = if (opened) result.reason.name else "openFailed",
                    ),
                )
            }
        }
    }

    private fun reportBlockedMigration(
        failure: DatabaseConversionBlockedException,
        operationId: String,
    ) {
        reporter.report(
            DbMigrationOutcome(
                outcome = "blocked",
                severity = DiagnosticSeverity.ERROR,
                migrationKind = "blocked",
                targetVersion = DatabaseSchema.CURRENT.version,
                sourceVersion = failure.sourceVersion,
                backupAvailable = failure.backupPath != null,
                operationId = operationId,
                reasonCode = failure.reason.name,
            ),
        )
    }

    private fun reportFailedMigration(
        failure: Exception,
        operationId: String,
    ) {
        reporter.report(
            DbMigrationOutcome(
                outcome = "failed",
                severity = DiagnosticSeverity.ERROR,
                migrationKind = "openFailed",
                targetVersion = DatabaseSchema.CURRENT.version,
                sourceVersion = null,
                backupAvailable = false,
                operationId = operationId,
                reasonCode = failure::class.simpleName ?: "unknown",
            ),
        )
    }

    private fun log(result: DatabaseConversionResult) {
        when (result) {
            is DatabaseConversionResult.NoConversion -> {
                return
            }

            is DatabaseConversionResult.BackedUpForUpgrade -> {
                logger.info(
                    "Backed up source version ${result.sourceVersion} -> current schema; " +
                        "backup at ${result.backupPath}",
                )
            }

            is DatabaseConversionResult.SalvagedFromNewer -> {
                logger.info(
                    "Salvaged source version ${result.sourceVersion} -> current schema; " +
                        "backup at ${result.backupPath}; copied ${result.copiedTables.size} " +
                        "tables, skipped ${result.skippedTables.size}, dropped ${result.droppedTables.size}",
                )
            }

            is DatabaseConversionResult.Recreated -> {
                val missingTable = result.missingTable?.let { table -> "; missing table $table" }.orEmpty()
                val missingColumn = result.missingColumn?.let { column -> "; missing column $column" }.orEmpty()
                logger.info(
                    "Recreated the database from source version ${result.sourceVersion} -> " +
                        "current schema (${result.reason})" +
                        "$missingTable$missingColumn; backup at ${result.backupPath}",
                )
            }
        }
    }
}
