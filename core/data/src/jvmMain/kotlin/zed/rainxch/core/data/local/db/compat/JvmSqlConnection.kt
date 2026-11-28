package zed.rainxch.core.data.local.db.compat

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL

private const val SQLITE_OPEN_READONLY = 0x00000001

internal fun openJvmConnection(path: String): SqlConnection = JvmSqlConnection(BundledSQLiteDriver().open(path))

internal fun openJvmReadOnlyConnection(path: String): SqlConnection =
    JvmSqlConnection(BundledSQLiteDriver().open(path, SQLITE_OPEN_READONLY))

private class JvmSqlConnection(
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
                },
            )
        }

    override fun close() {
        connection.close()
    }
}
