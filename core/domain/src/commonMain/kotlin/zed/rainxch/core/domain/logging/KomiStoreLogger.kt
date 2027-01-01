package zed.rainxch.core.domain.logging

interface KomiStoreLogger {
    fun debug(message: String)

    fun info(message: String)

    fun warn(
        message: String,
        throwable: Throwable? = null,
    )

    fun error(
        message: String,
        throwable: Throwable? = null,
    )

    fun withTag(tag: String): KomiStoreLogger = this
}
