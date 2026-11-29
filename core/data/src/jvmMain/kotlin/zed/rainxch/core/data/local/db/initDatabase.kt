package zed.rainxch.core.data.local.db

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import zed.rainxch.core.data.local.DesktopAppDataPaths
import zed.rainxch.core.data.local.db.compat.BACKUP_DIRECTORY_NAME
import zed.rainxch.core.data.local.db.compat.DatabaseBootstrap
import zed.rainxch.core.data.local.db.compat.DatabaseConversion
import zed.rainxch.core.data.local.db.compat.DatabaseImport
import zed.rainxch.core.data.local.db.compat.DatabaseSchema
import zed.rainxch.core.data.local.db.compat.JvmDatabaseFileOperations
import zed.rainxch.core.data.local.db.compat.JvmDatabaseTargetFactory
import zed.rainxch.core.data.local.db.compat.SqliteSchemaInspector
import zed.rainxch.core.data.local.db.compat.SqliteTableCopier
import zed.rainxch.core.data.local.db.compat.openJvmConnection
import zed.rainxch.core.data.local.db.compat.openJvmReadOnlyConnection
import zed.rainxch.core.data.local.db.migrations.MIGRATIONS
import java.io.File

private val databaseStartupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

fun initDatabase(): AppDatabase = createDatabaseBootstrap().openBlocking()

internal fun createDatabaseBootstrap(): DatabaseBootstrap {
    val files = JvmDatabaseFileOperations()
    val conversion =
        DatabaseConversion(
            schema = DatabaseSchema.CURRENT,
            inspector = SqliteSchemaInspector(::openJvmReadOnlyConnection),
            files = files,
            backupRoot = { File(DesktopAppDataPaths.appDataDir(), BACKUP_DIRECTORY_NAME).path },
            importer =
                DatabaseImport(
                    targetFactory = JvmDatabaseTargetFactory(),
                    copier = SqliteTableCopier(::openJvmConnection),
                    files = files,
                ),
        )
    return DatabaseBootstrap(
        scope = databaseStartupScope,
        databasePath = { File(DesktopAppDataPaths.appDataDir(), "github_store.db").absolutePath },
        conversion = conversion,
        openDatabase = { path -> buildDatabase(File(path)) },
        beforePrepare = {
            DesktopAppDataPaths.migrateFromTmpIfNeeded("github_store.db-wal")
            DesktopAppDataPaths.migrateFromTmpIfNeeded("github_store.db-shm")
            DesktopAppDataPaths.migrateFromTmpIfNeeded("github_store.db")
        },
    )
}

@Suppress("SpreadOperator")
internal fun buildDatabase(dbFile: File): AppDatabase =
    Room
        .databaseBuilder<AppDatabase>(
            name = dbFile.absolutePath,
        ).setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .addMigrations(*MIGRATIONS)
        .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
        .build()
