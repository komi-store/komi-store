package zed.rainxch.core.data.local.db.compat

internal fun interface DatabaseTargetFactory {
    fun create(path: String)
}
