package zed.rainxch.core.data.local.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection

// DB26 shipped without the library snapshot columns. Adding them here keeps already published
// DB26 installs on a real migration instead of recreating the database at the same version.
val MIGRATION_26_27 =
    object : Migration(26, 27) {
        override fun migrate(connection: SQLiteConnection) {
            connection.addLibrarySnapshotColumns()
        }
    }
