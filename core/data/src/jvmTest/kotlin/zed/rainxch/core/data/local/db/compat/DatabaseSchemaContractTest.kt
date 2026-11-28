package zed.rainxch.core.data.local.db.compat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.io.nameWithoutExtension
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DatabaseSchemaContractTest {
    @Test
    fun the_declared_current_version_matches_the_latest_exported_schema() {
        val exported =
            File(SCHEMA_PATH)
                .parentFile
                .listFiles { file -> file.extension == "json" }
                ?.mapNotNull { file -> file.nameWithoutExtension.toIntOrNull() }
                ?.maxOrNull()

        assertEquals(CURRENT_SCHEMA_VERSION, exported)
    }

    @Test
    fun the_contract_covers_the_exported_db26_schema() {
        val root =
            Json
                .parseToJsonElement(File(SCHEMA_PATH).readText())
                .jsonObject
                .getValue("database")
                .jsonObject
        val exported =
            root
                .getValue("entities")
                .jsonArray
                .associate { entity ->
                    val table =
                        entity.jsonObject
                            .getValue("tableName")
                            .jsonPrimitive.content
                    val columns =
                        entity.jsonObject
                            .getValue("fields")
                            .jsonArray
                            .map { field ->
                                field.jsonObject
                                    .getValue("columnName")
                                    .jsonPrimitive.content
                            }.toSet()
                    table to columns
                }

        val declared = DB26_CONTRACT.required.keys + DB26_CONTRACT.optional.keys
        assertTrue(
            exported.keys.all { it in declared },
            "Undeclared DB26 tables: ${exported.keys - declared}",
        )

        DB26_CONTRACT.required.forEach { (table, columns) ->
            val actual = exported[table]
            assertTrue(actual != null, "Missing required table: $table")
            assertTrue(
                actual.containsAll(columns),
                "Missing required columns in $table: ${columns - actual}",
            )
        }
        DB26_CONTRACT.optional.forEach { (table, columns) ->
            val actual = exported[table]
            assertTrue(actual != null, "Missing optional table: $table")
            assertTrue(
                actual.containsAll(columns),
                "Missing optional columns in $table: ${columns - actual}",
            )
        }
    }

    private companion object {
        const val SCHEMA_PATH = "schemas/zed.rainxch.core.data.local.db.AppDatabase/26.json"
    }
}
