package zed.rainxch.core.data.local.db.compat

internal fun interface DatabaseFileInspector {
    fun inspect(path: String): SchemaInventory
}
