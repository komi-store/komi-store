package zed.rainxch.core.data.local.db.compat

internal const val TARGET_SCHEMA = "main"
internal const val SOURCE_SCHEMA = "imported"

internal object DatabaseSql {
    const val USER_VERSION = "PRAGMA user_version"
    const val INTEGRITY_CHECK = "PRAGMA integrity_check"

    // Without it SQLite rejects a cut off file as a whole, although most of its tables can still be read.
    const val TOLERATE_DAMAGE = "PRAGMA writable_schema = ON"
    const val BEGIN_TRANSACTION = "BEGIN"
    const val ROLLBACK_TRANSACTION = "ROLLBACK"

    const val TABLE_NAMES =
        "SELECT name FROM sqlite_master WHERE type = 'table' " +
            "AND name NOT LIKE 'sqlite_%' AND name != 'room_master_table'"

    fun tableInfo(table: String): String = "PRAGMA table_info(${quote(table)})"

    fun tableInfo(
        schema: String,
        table: String,
    ): String = "PRAGMA $schema.table_info(${quote(table)})"

    fun attach(path: String): String = "ATTACH DATABASE '${path.replace("'", "''")}' AS $SOURCE_SCHEMA"

    fun detach(): String = "DETACH DATABASE $SOURCE_SCHEMA"

    fun insertFrom(
        table: String,
        columns: List<String>,
    ): String {
        val quotedTable = quote(table)
        val quotedColumns = columns.joinToString(", ") { quote(it) }
        return "INSERT INTO $TARGET_SCHEMA.$quotedTable ($quotedColumns) " +
            "SELECT $quotedColumns FROM $SOURCE_SCHEMA.$quotedTable"
    }

    // Without the limit SQLite looks for one more row, and after the last row before a damaged page that fails.
    fun onlyRows(
        insert: String,
        rowIds: List<Long>,
    ): String = "$insert WHERE rowid BETWEEN ${rowIds.first()} AND ${rowIds.last()} LIMIT ${rowIds.size}"

    fun rowIds(
        table: String,
        range: LongRange,
        isAscending: Boolean,
    ): String =
        "SELECT rowid FROM $SOURCE_SCHEMA.${quote(table)} WHERE rowid BETWEEN ${range.first} AND ${range.last} " +
            "ORDER BY rowid ${if (isAscending) "ASC" else "DESC"}"

    fun hasRows(table: String): String = "SELECT EXISTS (SELECT 1 FROM $TARGET_SCHEMA.${quote(table)})"

    private fun quote(identifier: String): String = "\"${identifier.replace("\"", "\"\"")}\""
}
