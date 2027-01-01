package zed.rainxch.core.data.local.db.compat

import zed.rainxch.core.domain.system.DatabaseRecoverySource.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals

class RecoveryNoticeStoreTest {
    private val allTables = DB27_CONTRACT.required.keys + DB27_CONTRACT.optional.keys

    @Test
    fun a_library_of_which_no_row_arrived_counts_as_started_empty() {
        assertEquals(Outcome.STARTED_EMPTY, outcome(skipped = setOf("installed_apps"), filled = setOf("seen_repos")))
    }

    @Test
    fun a_damaged_table_that_kept_some_rows_counts_as_partly_restored() {
        assertEquals(Outcome.PARTLY_RESTORED, outcome(skipped = setOf("installed_apps"), filled = setOf("installed_apps")))
    }

    @Test
    fun a_lost_cache_or_an_empty_library_counts_as_restored() {
        assertEquals(Outcome.RESTORED, outcome(skipped = setOf("cache_entries"), filled = setOf("favorite_repos")))
        assertEquals(Outcome.RESTORED, outcome(skipped = emptySet(), filled = emptySet()))
    }

    private fun outcome(
        skipped: Set<String>,
        filled: Set<String>,
    ): Outcome? =
        DatabaseConversionResult
            .SalvagedFromNewer(
                sourceVersion = CURRENT_SCHEMA_VERSION,
                backupPath = TEST_BACKUP,
                droppedTables = emptySet(),
                copiedTables = allTables - skipped,
                skippedTables = skipped,
                filledTables = filled,
            ).toNotice()
            ?.outcome
}
