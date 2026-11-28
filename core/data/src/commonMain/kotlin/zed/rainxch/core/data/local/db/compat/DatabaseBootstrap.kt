package zed.rainxch.core.data.local.db.compat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.logging.KermitLogger

internal class DatabaseBootstrap(
    private val scope: CoroutineScope,
    private val databasePath: () -> String,
    private val conversion: DatabaseConversion,
    private val openDatabase: (String) -> AppDatabase,
    private val beforePrepare: () -> Unit = {},
) {
    private val logger = KermitLogger.withTag("DatabaseBootstrap")

    private val database: Deferred<AppDatabase> =
        scope.async(start = CoroutineStart.LAZY) {
            beforePrepare()
            val path = databasePath()
            log(conversion.convert(path))
            openDatabase(path)
        }

    // The conversion runs on the supplied startup scope, never on the calling thread. Callers that
    // can suspend use open(); the synchronous Koin provider uses openBlocking().
    suspend fun open(): AppDatabase {
        database.start()
        return database.await()
    }

    fun openBlocking(): AppDatabase = runBlocking { open() }

    private fun log(result: DatabaseConversionResult) {
        when (result) {
            is DatabaseConversionResult.NoConversion -> {
                return
            }

            is DatabaseConversionResult.BackedUpForMigration -> {
                logger.info(
                    "Backed up database version ${result.fromVersion} to ${result.backupPath}",
                )
            }

            is DatabaseConversionResult.Imported -> {
                logger.info(
                    "Imported database version ${result.fromVersion} into the current schema; " +
                        "backup at ${result.backupPath}; copied ${result.copiedTables.size} " +
                        "tables, skipped ${result.skippedTables.size}, dropped ${result.droppedTables.size}",
                )
            }

            is DatabaseConversionResult.Recreated -> {
                logger.info(
                    "Recreated the database from version ${result.fromVersion} (${result.reason}); " +
                        "backup at ${result.backupPath}",
                )
            }

            is DatabaseConversionResult.ResetAfterFailedImport -> {
                logger.error(
                    "Database import failed; starting from a fresh database. " +
                        "The backup is kept at ${result.backupPath}",
                    result.cause,
                )
            }
        }
    }
}
