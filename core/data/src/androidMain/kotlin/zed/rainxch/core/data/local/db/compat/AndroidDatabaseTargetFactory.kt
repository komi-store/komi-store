package zed.rainxch.core.data.local.db.compat

import android.content.Context
import androidx.room.Room
import androidx.room.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.migrations.MIGRATIONS

internal class AndroidDatabaseTargetFactory(
    private val context: Context,
) : DatabaseTargetFactory {
    @Suppress("SpreadOperator")
    override fun create(path: String) {
        val database =
            Room
                .databaseBuilder<AppDatabase>(
                    context = context.applicationContext,
                    name = path,
                ).setDriver(BundledSQLiteDriver())
                .setQueryCoroutineContext(Dispatchers.IO)
                .addMigrations(*MIGRATIONS)
                .build()
        try {
            runBlocking { database.useWriterConnection { } }
        } finally {
            database.close()
        }
    }
}
