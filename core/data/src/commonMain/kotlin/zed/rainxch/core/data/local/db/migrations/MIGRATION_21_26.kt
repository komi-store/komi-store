package zed.rainxch.core.data.local.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

// Public DB21 baseline to the final update schema. DB22-25 were never released, so there is no
// reason to make users and reviewers walk through those intermediate versions.
//
// DB21 never had an update-state revision column, so the fence starts empty; its first update
// check ensures revision zero before advancing.
val MIGRATION_21_26 =
    object : Migration(21, 26) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL(
                "ALTER TABLE installed_apps ADD COLUMN boundAt INTEGER DEFAULT NULL",
            )
            connection.execSQL(
                "ALTER TABLE installed_apps ADD COLUMN pendingInstallVersionCode INTEGER DEFAULT NULL",
            )
            connection.execSQL(
                "ALTER TABLE installed_apps ADD COLUMN pendingInstallStartedAt INTEGER DEFAULT NULL",
            )
            connection.execSQL(
                "ALTER TABLE installed_apps ADD COLUMN detectAssetRebuildsInRelease INTEGER NOT NULL DEFAULT 1",
            )
            connection.execSQL(
                "ALTER TABLE installed_apps ADD COLUMN updateMetadataJson TEXT DEFAULT NULL",
            )
            connection.createUpdateFencesTable()
            connection.execSQL(
                """
                UPDATE installed_apps
                   SET pendingInstallStartedAt = installedAt
                 WHERE isPendingInstall = 1
                   AND pendingInstallStartedAt IS NULL
                """.trimIndent(),
            )
        }
    }
