package zed.rainxch.core.data.local.db

import android.content.Context
import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import zed.rainxch.core.data.local.db.compat.AndroidDatabaseTargetFactory
import zed.rainxch.core.data.local.db.compat.BACKUP_DIRECTORY_NAME
import zed.rainxch.core.data.local.db.compat.DatabaseBootstrap
import zed.rainxch.core.data.local.db.compat.DatabaseConversion
import zed.rainxch.core.data.local.db.compat.DatabaseSalvage
import zed.rainxch.core.data.local.db.compat.DatabaseSchema
import zed.rainxch.core.data.local.db.compat.LocalDatabaseFileOperations
import zed.rainxch.core.data.local.db.compat.RecoveryNoticeStore
import zed.rainxch.core.data.local.db.compat.SqliteSchemaInspector
import zed.rainxch.core.data.local.db.compat.SqliteTableCopier
import zed.rainxch.core.data.local.db.compat.openBundledConnection
import zed.rainxch.core.data.local.db.compat.openBundledReadOnlyConnection
import zed.rainxch.core.data.local.db.migrations.MIGRATIONS
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import java.io.File

private val databaseStartupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

internal fun createDatabaseBootstrap(
    context: Context,
    reporter: DiagnosticReporter = NoOpDiagnosticReporter,
): DatabaseBootstrap {
    val appContext = context.applicationContext
    val files = LocalDatabaseFileOperations()
    val conversion =
        DatabaseConversion(
            schema = DatabaseSchema.CURRENT,
            inspector = SqliteSchemaInspector(::openBundledReadOnlyConnection, ::openBundledConnection),
            files = files,
            backupRoot = { backupRoot(appContext).path },
            salvage =
                DatabaseSalvage(
                    targetFactory = AndroidDatabaseTargetFactory(appContext),
                    copier = SqliteTableCopier(::openBundledConnection),
                    files = files,
                ),
        )
    return DatabaseBootstrap(
        scope = databaseStartupScope,
        databasePath = { appContext.getDatabasePath("github_store.db").absolutePath },
        conversion = conversion,
        openDatabase = { path -> buildDatabase(appContext, File(path)) },
        openTemporary = { buildTemporaryDatabase(appContext) },
        notices = RecoveryNoticeStore(files),
        reporter = reporter,
    )
}

private fun backupRoot(context: Context): File =
    context.getExternalFilesDir(BACKUP_DIRECTORY_NAME)
        ?: File(context.filesDir, BACKUP_DIRECTORY_NAME)

@Suppress("SpreadOperator")
private fun buildDatabase(
    context: Context,
    dbFile: File,
): AppDatabase =
    Room
        .databaseBuilder<AppDatabase>(
            context = context,
            name = dbFile.absolutePath,
        ).setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .addMigrations(*MIGRATIONS)
        .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
        .build()

private fun buildTemporaryDatabase(context: Context): AppDatabase =
    Room
        .inMemoryDatabaseBuilder<AppDatabase>(context)
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
