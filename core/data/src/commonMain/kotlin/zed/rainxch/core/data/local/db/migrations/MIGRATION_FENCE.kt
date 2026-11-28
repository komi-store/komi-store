package zed.rainxch.core.data.local.db.migrations

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

private const val COLUMN_NAME = 1
private const val COLUMN_TYPE = 2
private const val COLUMN_NOT_NULL = 3
private const val COLUMN_DEFAULT = 4

internal fun SQLiteConnection.createUpdateFencesTable() {
    execSQL(
        "CREATE TABLE IF NOT EXISTS update_fences " +
            "(packageName TEXT NOT NULL, revision INTEGER NOT NULL, PRIMARY KEY(packageName))",
    )
}

internal fun SQLiteConnection.hasColumn(
    table: String,
    column: String,
): Boolean =
    prepare("PRAGMA table_info($table)").use { statement ->
        while (statement.step()) {
            if (statement.getText(COLUMN_NAME) == column) return@use true
        }
        false
    }

// SQLite cannot drop a column before 3.35 and Android ships an older framework SQLite, so the
// table is rebuilt from its own declared shape. Copying the declarations keeps every default and
// NOT NULL marker Room validates on open.
internal fun SQLiteConnection.removeInstalledAppsRevisionColumn() {
    if (!hasColumn("installed_apps", "updateStateRevision")) return

    val declarations = mutableListOf<String>()
    val retained = mutableListOf<String>()
    prepare("PRAGMA table_info(installed_apps)").use { statement ->
        while (statement.step()) {
            val name = statement.getText(COLUMN_NAME)
            if (name == "updateStateRevision") continue
            val type = statement.getText(COLUMN_TYPE)
            val notNull = statement.getLong(COLUMN_NOT_NULL) == 1L
            val defaultValue = if (statement.isNull(COLUMN_DEFAULT)) null else statement.getText(COLUMN_DEFAULT)
            retained += name
            declarations +=
                buildString {
                    appendQuoted(name)
                    append(' ')
                    append(type)
                    if (notNull) append(" NOT NULL")
                    if (defaultValue != null) {
                        append(" DEFAULT ")
                        append(defaultValue)
                    }
                }
        }
    }

    val columns = retained.joinToString { name -> "\"$name\"" }
    execSQL(
        "CREATE TABLE installed_apps_fence_rebuild " +
            "(${declarations.joinToString()}, PRIMARY KEY(packageName))",
    )
    execSQL(
        "INSERT INTO installed_apps_fence_rebuild ($columns) " +
            "SELECT $columns FROM installed_apps",
    )
    execSQL("DROP TABLE installed_apps")
    execSQL("ALTER TABLE installed_apps_fence_rebuild RENAME TO installed_apps")
}

private fun StringBuilder.appendQuoted(name: String) {
    append('"')
    append(name.replace("\"", "\"\""))
    append('"')
}
