package zed.rainxch.core.data.local.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

// Local DB25 test builds carry the update fields, including updateStateRevision. That column moves
// to update_fences, so its values seed the fence before the revision column is rebuilt away and
// the final metadata column is added. A fence row that already exists wins when it is ahead: the
// revision never moves backwards.
val MIGRATION_25_26 =
    object : Migration(25, 26) {
        override fun migrate(connection: SQLiteConnection) {
            connection.createUpdateFencesTable()
            if (connection.hasColumn("installed_apps", "updateStateRevision")) {
                connection.execSQL(
                    """
                    INSERT OR IGNORE INTO update_fences (packageName, revision)
                    SELECT packageName, updateStateRevision FROM installed_apps
                    """.trimIndent(),
                )
                connection.execSQL(
                    """
                    UPDATE update_fences
                       SET revision = (
                               SELECT updateStateRevision FROM installed_apps
                                WHERE installed_apps.packageName = update_fences.packageName
                           )
                     WHERE EXISTS (
                               SELECT 1 FROM installed_apps
                                WHERE installed_apps.packageName = update_fences.packageName
                                  AND installed_apps.updateStateRevision > update_fences.revision
                           )
                    """.trimIndent(),
                )
                connection.removeInstalledAppsRevisionColumn()
            }
            if (!connection.hasColumn("installed_apps", "updateMetadataJson")) {
                connection.execSQL(
                    "ALTER TABLE installed_apps ADD COLUMN updateMetadataJson TEXT DEFAULT NULL",
                )
            }
            if (!connection.hasColumn("installed_apps", "pendingInstallStartedAt")) {
                connection.execSQL(
                    "ALTER TABLE installed_apps ADD COLUMN pendingInstallStartedAt INTEGER DEFAULT NULL",
                )
            }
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
