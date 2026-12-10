package zed.rainxch.core.data.local.db.compat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CompatibilityPlannerTest {
    private val contract =
        TableContract(
            required =
                mapOf(
                    "installed_apps" to setOf("packageName", "isUpdateAvailable", "boundAt"),
                    "favorite_repos" to setOf("repoId"),
                ),
            optional = mapOf("cache_entries" to setOf("key")),
        )

    @Test
    fun an_empty_database_is_fresh() {
        val plan = plan(version = 0, tables = emptyMap())

        assertIs<CompatibilityPlan.CreateFresh>(plan)
    }

    @Test
    fun a_version_zero_database_with_tables_is_recreated() {
        val plan = plan(version = 0, tables = validTables())

        val recreate = assertIs<CompatibilityPlan.Recreate>(plan)
        assertEquals(CompatibilityPlan.Reason.UNVERSIONED, recreate.reason)
    }

    @Test
    fun current_schema_opens_in_place() {
        val plan = plan(version = CURRENT, tables = validTables())

        assertIs<CompatibilityPlan.NoConversion>(plan)
    }

    @Test
    fun an_older_schema_is_upgraded_by_room_migrations() {
        val plan = plan(version = 21, tables = validTables())

        assertIs<CompatibilityPlan.UpgradeFromOlder>(plan)
    }

    @Test
    fun an_older_database_is_upgraded_by_room_even_when_newer_columns_are_absent() {
        val plan =
            plan(
                version = 17,
                tables = mapOf("installed_apps" to setOf("packageName")),
            )

        assertIs<CompatibilityPlan.UpgradeFromOlder>(plan)
    }

    @Test
    fun newer_additive_schema_is_salvaged() {
        val plan = plan(version = 27, tables = validTables() + ("future_table" to setOf("id")))

        val salvaged = assertIs<CompatibilityPlan.SalvageFromNewer>(plan)
        assertEquals(27, salvaged.sourceVersion)
        assertEquals(setOf("installed_apps", "favorite_repos", "cache_entries"), salvaged.tables)
        assertTrue(salvaged.droppedTables.isEmpty())
    }

    @Test
    fun a_missing_optional_table_is_dropped_without_blocking_the_salvage() {
        val plan = plan(version = 27, tables = validTables() - "cache_entries")

        val salvaged = assertIs<CompatibilityPlan.SalvageFromNewer>(plan)
        assertEquals(setOf("cache_entries"), salvaged.droppedTables)
        assertEquals(setOf("installed_apps", "favorite_repos"), salvaged.tables)
    }

    @Test
    fun an_optional_table_with_a_changed_shape_is_dropped() {
        val plan =
            plan(
                version = 27,
                tables = validTables() + ("cache_entries" to setOf("id")),
            )

        val salvaged = assertIs<CompatibilityPlan.SalvageFromNewer>(plan)
        assertEquals(setOf("cache_entries"), salvaged.droppedTables)
    }

    @Test
    fun a_missing_required_table_requires_recreation() {
        val plan = plan(version = 27, tables = validTables() - "installed_apps")

        val recreate = assertIs<CompatibilityPlan.Recreate>(plan)
        assertEquals(CompatibilityPlan.Reason.MISSING_REQUIRED_TABLE, recreate.reason)
        assertEquals("installed_apps", recreate.missingTable)
    }

    @Test
    fun a_missing_required_column_requires_recreation() {
        val plan =
            plan(
                version = 27,
                tables = validTables() + ("favorite_repos" to setOf("id")),
            )

        val recreate = assertIs<CompatibilityPlan.Recreate>(plan)
        assertEquals(CompatibilityPlan.Reason.MISSING_REQUIRED_COLUMN, recreate.reason)
        assertEquals("repoId", recreate.missingColumn)
    }

    @Test
    fun an_unreadable_database_is_blocked_not_recreated() {
        val plan =
            CompatibilityPlanner.plan(
                inventory =
                    SchemaInventory(
                        userVersion = 0,
                        tables = emptyMap(),
                        integrityOk = false,
                        unreadable = true,
                    ),
                targetVersion = CURRENT,
                contract = contract,
            )

        assertIs<CompatibilityPlan.Unreadable>(plan)
    }

    @Test
    fun a_corrupt_database_requires_recreation() {
        val plan =
            CompatibilityPlanner.plan(
                inventory =
                    SchemaInventory(
                        userVersion = 27,
                        tables = validTables(),
                        integrityOk = false,
                    ),
                targetVersion = CURRENT,
                contract = contract,
            )

        val recreate = assertIs<CompatibilityPlan.Recreate>(plan)
        assertEquals(CompatibilityPlan.Reason.CORRUPT, recreate.reason)
    }

    @Test
    fun an_unreadable_version_requires_recreation() {
        val plan = plan(version = -1, tables = validTables())

        val recreate = assertIs<CompatibilityPlan.Recreate>(plan)
        assertEquals(CompatibilityPlan.Reason.UNREADABLE_VERSION, recreate.reason)
    }

    private fun plan(
        version: Int,
        tables: Map<String, Set<String>>,
    ): CompatibilityPlan =
        CompatibilityPlanner.plan(
            inventory = SchemaInventory(userVersion = version, tables = tables),
            targetVersion = CURRENT,
            contract = contract,
        )

    private fun validTables(): Map<String, Set<String>> =
        mapOf(
            "installed_apps" to setOf("packageName", "isUpdateAvailable", "boundAt"),
            "favorite_repos" to setOf("repoId"),
            "cache_entries" to setOf("key"),
        )

    private companion object {
        const val CURRENT = 26
    }
}
