package zed.rainxch.core.data.local.db.migrations

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

internal fun SQLiteConnection.addLibrarySnapshotColumns() {
    addColumnIfMissing("seen_repos", "stargazersCount", "INTEGER DEFAULT NULL")
    addColumnIfMissing("seen_repos", "platformNames", "TEXT DEFAULT NULL")
    addColumnIfMissing("seen_repos", "latestReleaseTag", "TEXT DEFAULT NULL")
    addColumnIfMissing("seen_repos", "visitKey", "TEXT DEFAULT NULL")
    addColumnIfMissing("favorite_repos", "stargazersCount", "INTEGER DEFAULT NULL")
    addColumnIfMissing("favorite_repos", "platformNames", "TEXT DEFAULT NULL")
    addColumnIfMissing("starred_repos", "platformNames", "TEXT DEFAULT NULL")
}

private fun SQLiteConnection.addColumnIfMissing(
    table: String,
    column: String,
    definition: String,
) {
    if (!hasColumn(table, column)) {
        execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
    }
}
