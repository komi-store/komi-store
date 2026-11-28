package zed.rainxch.core.data.local.db.compat

internal class DatabaseSchema(
    val version: Int,
    val contract: TableContract,
) {
    companion object {
        val CURRENT = DatabaseSchema(CURRENT_SCHEMA_VERSION, DB26_CONTRACT)
    }
}
