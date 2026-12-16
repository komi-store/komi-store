package zed.rainxch.core.data.local.db

import android.content.Context
import androidx.room.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import zed.rainxch.core.data.local.db.compat.AndroidDatabaseFileOperations
import zed.rainxch.core.data.local.db.compat.AndroidDatabaseTargetFactory
import zed.rainxch.core.data.local.db.compat.BACKUP_DIRECTORY_NAME
import zed.rainxch.core.data.local.db.compat.DatabaseBootstrap
import zed.rainxch.core.data.local.db.compat.DatabaseConversion
import zed.rainxch.core.data.local.db.compat.DatabaseSalvage
import zed.rainxch.core.data.local.db.compat.DatabaseSchema
import zed.rainxch.core.data.local.db.compat.SqliteSchemaInspector
import zed.rainxch.core.data.local.db.compat.SqliteTableCopier
import zed.rainxch.core.data.local.db.compat.openAndroidReadOnlyConnection
import zed.rainxch.core.data.local.db.compat.openAndroidReadWriteConnection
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
    val files = AndroidDatabaseFileOperations()
    val conversion =
        DatabaseConversion(
            schema = DatabaseSchema.CURRENT,
            inspector = SqliteSchemaInspector(::openAndroidReadOnlyConnection),
            files = files,
            backupRoot = { backupRoot(appContext).path },
            salvage =
                DatabaseSalvage(
                    targetFactory = AndroidDatabaseTargetFactory(appContext),
                    copier = SqliteTableCopier(::openAndroidReadWriteConnection),
                    files = files,
                ),
        )
    return DatabaseBootstrap(
        scope = databaseStartupScope,
        databasePath = { appContext.getDatabasePath("github_store.db").absolutePath },
        conversion = conversion,
        openDatabase = { path -> buildDatabase(appContext, File(path)) },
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
        ).setQueryCoroutineContext(Dispatchers.IO)
        .addMigrations(*MIGRATIONS)
        .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
        .build()

// Temporary compatibility seam for the pre-final PlatformModule until the final DI layer.
@Suppress("SpreadOperator")
fun initDatabase(context: Context): AppDatabase {
    val appContext = context.applicationContext
    val dbFile = appContext.getDatabasePath("github_store.db")
    return buildDatabase(appContext, dbFile)
}
