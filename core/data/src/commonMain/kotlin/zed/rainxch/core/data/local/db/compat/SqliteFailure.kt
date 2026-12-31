package zed.rainxch.core.data.local.db.compat

private const val PRIMARY_CODE_MASK = 0xFF
private const val SQLITE_PERM = 3
private const val SQLITE_BUSY = 5
private const val SQLITE_LOCKED = 6
private const val SQLITE_NOMEM = 7
private const val SQLITE_READONLY = 8
private const val SQLITE_IOERR = 10
private const val SQLITE_CORRUPT = 11
private const val SQLITE_FULL = 13
private const val SQLITE_CANTOPEN = 14
private const val SQLITE_PROTOCOL = 15
private const val SQLITE_NOTADB = 26

private val DAMAGE_CODES = setOf(SQLITE_CORRUPT, SQLITE_NOTADB)
private val STORAGE_CODES =
    setOf(
        SQLITE_PERM,
        SQLITE_BUSY,
        SQLITE_LOCKED,
        SQLITE_NOMEM,
        SQLITE_READONLY,
        SQLITE_IOERR,
        SQLITE_FULL,
        SQLITE_CANTOPEN,
        SQLITE_PROTOCOL,
    )
private val ERROR_CODE = Regex("""Error code: (\d+)""")

// The bundled driver throws one exception type for every SQLite error, so the result code is only in the message.
private fun Throwable.sqliteErrorCode(): Int? =
    generateSequence(this) { it.cause }
        .firstNotNullOfOrNull { failure -> ERROR_CODE.find(failure.message.orEmpty()) }
        ?.let { match -> match.groupValues[1].toIntOrNull() }
        ?.and(PRIMARY_CODE_MASK)

internal fun Throwable.isDatabaseDamage(): Boolean = sqliteErrorCode() in DAMAGE_CODES

// Locked, full or unwritable storage says nothing about the database itself: its file must stay as it is.
internal fun Throwable.isStorageFailure(): Boolean = sqliteErrorCode() in STORAGE_CODES

// False when SQLite refuses the statement. A storage failure is thrown on: a copy that goes on without the
// refused rows would lose good data.
@Suppress("TooGenericExceptionCaught")
internal inline fun succeeds(statement: () -> Unit): Boolean =
    try {
        statement()
        true
    } catch (failure: Exception) {
        if (failure.isStorageFailure()) throw failure
        false
    }
