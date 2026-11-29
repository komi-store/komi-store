package zed.rainxch.core.data.local.db.compat

import androidx.room.useWriterConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.logging.KermitLogger
import zed.rainxch.core.domain.system.DatabaseRecoverySource

@Suppress("TooGenericExceptionCaught")
internal class DatabaseBootstrap(
    private val scope: CoroutineScope,
    private val databasePath: () -> String,
    private val conversion: DatabaseConversion,
    private val openDatabase: (String) -> AppDatabase,
    private val beforePrepare: () -> Unit = {},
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
            try {
                val conversionResult = conversion.convert(path)
                log(conversionResult)
                if (conversionResult.isRecovery()) recordRecovery(conversionResult)
                val database =
                    try {
                        openAndVerify(path)
                    } catch (failure: Exception) {
                        val recovery = conversion.recoverAfterOpenFailure(path)
                        if (recovery is DatabaseConversionResult.NoConversion) throw failure
                        log(recovery)
                        if (recovery.isRecovery()) recordRecovery(recovery)
                        openAndVerify(path)
                    }
                _state.value = DatabaseGateState.Ready(database)
                database
            } catch (failure: DatabaseConversionBlockedException) {
                _state.value = DatabaseGateState.Recoverable(failure)
                throw failure
            } catch (failure: Exception) {
                _state.value = DatabaseGateState.Blocked(failure)
                throw failure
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
        return notice
    }

    private suspend fun openAndVerify(path: String): AppDatabase {
        val db = openDatabase(path)
        try {
            db.useWriterConnection { }
            return db
        } catch (failure: Exception) {
            runCatching { db.close() }
            throw failure
        }
    }

    private fun recordRecovery(result: DatabaseConversionResult) {
        _recovery.value = result
        _recoveryNotice.value = result.toNotice()
    }

    private fun DatabaseConversionResult.isRecovery(): Boolean =
        this is DatabaseConversionResult.SalvagedFromNewer ||
            this is DatabaseConversionResult.Recreated ||
            this is DatabaseConversionResult.ResetAfterFailedSalvage

    private fun DatabaseConversionResult.toNotice(): DatabaseRecoverySource.Notice =
        when (this) {
            is DatabaseConversionResult.SalvagedFromNewer -> {
                DatabaseRecoverySource.Notice(
                    fromVersion = sourceVersion,
                    backupPath = backupPath,
                    droppedTables = droppedTables,
                    wasRecreated = false,
                )
            }

            is DatabaseConversionResult.Recreated -> {
                DatabaseRecoverySource.Notice(
                    fromVersion = sourceVersion,
                    backupPath = backupPath,
                    wasRecreated = true,
                )
            }

            is DatabaseConversionResult.ResetAfterFailedSalvage -> {
                DatabaseRecoverySource.Notice(
                    fromVersion = sourceVersion,
                    backupPath = backupPath,
                    wasRecreated = true,
                )
            }

            is DatabaseConversionResult.BackedUpForUpgrade,
            is DatabaseConversionResult.NoConversion,
            -> {
                error("Only a recovery result can become a notice")
            }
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

            is DatabaseConversionResult.ResetAfterFailedSalvage -> {
                logger.error(
                    "Database salvage failed; starting from a fresh database. " +
                        "The backup is kept at ${result.backupPath}",
                    result.cause,
                )
            }
        }
    }
}
