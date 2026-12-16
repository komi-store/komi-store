package zed.rainxch.core.data.local.db.compat

import kotlin.test.Test
import kotlin.test.assertEquals

class TableCopyPlannerTest {
    @Test
    fun copies_the_intersection_of_target_and_source_columns() {
        val plan =
            TableCopyPlanner.plan(
                tables = setOf("installed_apps", "favorite_repos"),
                targetColumns =
                    mapOf(
                        "installed_apps" to setOf("packageName", "repoId", "newColumn"),
                        "favorite_repos" to setOf("repoId", "newColumn"),
                    ),
                sourceColumns =
                    mapOf(
                        "installed_apps" to setOf("packageName", "repoId", "futureColumn"),
                        "favorite_repos" to setOf("repoId"),
                    ),
            )

        assertEquals(setOf("installed_apps", "favorite_repos"), plan.copiedTables)
        assertEquals(emptySet(), plan.skippedTables)
        assertEquals(
            listOf(
                "INSERT INTO main.\"installed_apps\" (\"packageName\", \"repoId\") " +
                    "SELECT \"packageName\", \"repoId\" FROM imported.\"installed_apps\"",
                "INSERT INTO main.\"favorite_repos\" (\"repoId\") " +
                    "SELECT \"repoId\" FROM imported.\"favorite_repos\"",
            ),
            plan.statements,
        )
    }

    @Test
    fun skips_tables_that_have_no_shared_columns() {
        val plan =
            TableCopyPlanner.plan(
                tables = setOf("installed_apps", "missing_in_source", "missing_in_target"),
                targetColumns =
                    mapOf(
                        "installed_apps" to setOf("packageName"),
                        "missing_in_source" to setOf("packageName"),
                    ),
                sourceColumns =
                    mapOf(
                        "installed_apps" to setOf("packageName"),
                        "missing_in_target" to setOf("packageName"),
                    ),
            )

        assertEquals(setOf("installed_apps"), plan.copiedTables)
        assertEquals(setOf("missing_in_source", "missing_in_target"), plan.skippedTables)
        assertEquals(1, plan.statements.size)
    }

    @Test
    fun quotes_identifiers_with_embedded_quotes() {
        val plan =
            TableCopyPlanner.plan(
                tables = setOf("app\"data"),
                targetColumns = mapOf("app\"data" to setOf("package\"Name")),
                sourceColumns = mapOf("app\"data" to setOf("package\"Name")),
            )

        assertEquals(
            listOf(
                "INSERT INTO main.\"app\"\"data\" (\"package\"\"Name\") " +
                    "SELECT \"package\"\"Name\" FROM imported.\"app\"\"data\"",
            ),
            plan.statements,
        )
    }
}
