package zed.rainxch.core.data.local.db.compat

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL

private const val SQLITE_OPEN_READONLY = 0x00000001

internal fun openBundledConnection(path: String): SqlConnection = BundledSqlConnection(BundledSQLiteDriver().open(path))

internal fun openBundledReadOnlyConnection(path: String): SqlConnection =
    BundledSqlConnection(BundledSQLiteDriver().open(path, SQLITE_OPEN_READONLY))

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

    fun long(column: Int): Long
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

internal fun SqlConnection.hasRows(table: String): Boolean =
    query(DatabaseSql.hasRows(table)) { rows -> rows.step() && rows.int(0) == 1 }

private class BundledSqlConnection(
    private val connection: SQLiteConnection,
) : SqlConnection {
    override fun execute(sql: String) {
        connection.execSQL(sql)
    }

    override fun <T> query(
        sql: String,
        read: (SqlRow) -> T,
    ): T =
        connection.prepare(sql).use { statement ->
            read(
                object : SqlRow {
                    override fun step(): Boolean = statement.step()

                    override fun text(column: Int): String = statement.getText(column)

                    override fun int(column: Int): Int = statement.getInt(column)

                    override fun long(column: Int): Long = statement.getLong(column)
                },
            )
        }

    override fun close() {
        connection.close()
    }
}
