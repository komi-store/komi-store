package zed.rainxch.core.data.local.db.compat

internal interface SqlConnection {
    fun execute(sql: String)

    fun <T> query(
        sql: String,
        read: (SqlRow) -> T,
    ): T

    fun close()
}

internal interface SqlRow {
    fun step(): Boolean

    fun text(column: Int): String

    fun int(column: Int): Int
}

internal inline fun <T> SqlConnection.useConnection(block: (SqlConnection) -> T): T =
    try {
        block(this)
    } finally {
        close()
    }

internal fun SqlConnection.columnsOf(
    schema: String,
    table: String,
): Set<String> =
    query(DatabaseSql.tableInfo(schema, table)) { rows ->
        buildSet {
            while (rows.step()) add(rows.text(1))
        }
    }
