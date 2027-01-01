package zed.rainxch.core.data.local.db.compat

internal sealed interface DatabaseProbe {
    data object Missing : DatabaseProbe

    data class Version(
        val userVersion: Int,
    ) : DatabaseProbe

    data object Damaged : DatabaseProbe

    data object Unreadable : DatabaseProbe
}

internal interface DatabaseFileInspector {
    fun probe(path: String): DatabaseProbe

    fun inspect(path: String): SchemaInventory

    fun repairReadWrite(path: String) = Unit

    companion object {
        fun inspectOnly(block: (String) -> SchemaInventory): DatabaseFileInspector =
            object : DatabaseFileInspector {
                override fun probe(path: String): DatabaseProbe = DatabaseProbe.Version(block(path).userVersion)

                override fun inspect(path: String): SchemaInventory = block(path)
            }
    }
}
