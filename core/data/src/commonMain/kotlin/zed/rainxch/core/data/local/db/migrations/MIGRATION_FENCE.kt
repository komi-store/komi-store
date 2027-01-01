package zed.rainxch.core.data.local.db.migrations

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

// PRAGMA table_info column positions.
private const val TABLE_INFO_NAME = 1
private const val TABLE_INFO_TYPE = 2
private const val TABLE_INFO_NOT_NULL = 3
private const val TABLE_INFO_DEFAULT_VALUE = 4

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
            if (statement.getText(TABLE_INFO_NAME) == column) return@use true
        }
        false
    }

// SQLite cannot drop a column before 3.35 and Android ships an older framework SQLite, so the
// table is rebuilt from its own declared shape. Copying the declarations keeps every default and
// NOT NULL marker Room validates on open. Dropping the table also deletes any explicit index or
// trigger created on it, and Room rejects a table that carries objects its entities do not
// declare, so such a database is refused before anything is dropped.
internal fun SQLiteConnection.removeInstalledAppsRevisionColumn() {
    if (!hasColumn("installed_apps", "updateStateRevision")) return

    val dependentObjects = installedAppsDependentObjects()
    check(dependentObjects.isEmpty()) {
        "installed_apps carries indexes or triggers Room does not declare, so the fence rebuild " +
            "would drop them: $dependentObjects"
    }

    val declarations = mutableListOf<String>()
    val retained = mutableListOf<String>()
    prepare("PRAGMA table_info(installed_apps)").use { statement ->
        while (statement.step()) {
            val name = statement.getText(TABLE_INFO_NAME)
            if (name == "updateStateRevision") continue
            val type = statement.getText(TABLE_INFO_TYPE)
            val notNull = statement.getLong(TABLE_INFO_NOT_NULL) == 1L
            val defaultValue =
                if (statement.isNull(TABLE_INFO_DEFAULT_VALUE)) {
                    null
                } else {
                    statement.getText(TABLE_INFO_DEFAULT_VALUE)
                }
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

// sqlite_master keeps the SQL of explicitly created objects only; the implicit indexes behind
// PRIMARY KEY and UNIQUE carry a null sql and come back with the recreated table.
private fun SQLiteConnection.installedAppsDependentObjects(): List<String> =
    prepare(
        "SELECT sql FROM sqlite_master " +
            "WHERE tbl_name = 'installed_apps' AND type IN ('index', 'trigger') AND sql IS NOT NULL",
    ).use { statement ->
        buildList {
            while (statement.step()) add(statement.getText(0))
        }
    }

private fun StringBuilder.appendQuoted(name: String) {
    append('"')
    append(name.replace("\"", "\"\""))
    append('"')
}
