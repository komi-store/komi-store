package zed.rainxch.core.data.local.db.compat

import android.database.sqlite.SQLiteDatabase

internal fun openAndroidReadOnlyConnection(path: String): SqlConnection =
    AndroidSqlConnection(SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY))

internal fun openAndroidReadWriteConnection(path: String): SqlConnection =
    AndroidSqlConnection(SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE))

private class AndroidSqlConnection(
    private val database: SQLiteDatabase,
) : SqlConnection {
    override fun execute(sql: String) {
        database.execSQL(sql)
    }

    override fun <T> query(
        sql: String,
        read: (SqlRow) -> T,
    ): T =
        database.rawQuery(sql, null).use { cursor ->
            read(
                object : SqlRow {
                    override fun step(): Boolean = cursor.moveToNext()

                    override fun text(column: Int): String = cursor.getString(column)

                    override fun int(column: Int): Int = cursor.getInt(column)
                },
            )
        }

    override fun close() {
        database.close()
    }
}
