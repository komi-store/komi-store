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
import zed.rainxch.core.data.local.db.compat.DatabaseImport
import zed.rainxch.core.data.local.db.compat.DatabaseSchema
import zed.rainxch.core.data.local.db.compat.SqliteSchemaInspector
import zed.rainxch.core.data.local.db.compat.SqliteTableCopier
import zed.rainxch.core.data.local.db.compat.openAndroidReadOnlyConnection
import zed.rainxch.core.data.local.db.compat.openAndroidReadWriteConnection
import zed.rainxch.core.data.local.db.migrations.MIGRATIONS
import java.io.File

private val databaseStartupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

fun initDatabase(context: Context): AppDatabase = createDatabaseBootstrap(context).openBlocking()

internal fun createDatabaseBootstrap(context: Context): DatabaseBootstrap {
    val appContext = context.applicationContext
    val files = AndroidDatabaseFileOperations()
    val conversion =
        DatabaseConversion(
            schema = DatabaseSchema.CURRENT,
            inspector = SqliteSchemaInspector(::openAndroidReadOnlyConnection),
            files = files,
            backupRoot = { backupRoot(appContext).path },
            importer =
                DatabaseImport(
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
