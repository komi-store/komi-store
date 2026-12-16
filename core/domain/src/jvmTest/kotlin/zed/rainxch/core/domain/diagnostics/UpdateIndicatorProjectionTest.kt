package zed.rainxch.core.domain.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals

class UpdateIndicatorProjectionTest {
    @Test
    fun pending_and_disabled_rows_are_hidden() {
        assertEquals(
            UpdateIndicatorState("hidden", "update"),
            projectUpdateIndicator(
                isPendingInstall = true,
                updateCheckEnabled = true,
                isUpdateAvailable = true,
                updateCheckIncomplete = false,
            ),
        )
        assertEquals(
            UpdateIndicatorState("hidden", "disabled"),
            projectUpdateIndicator(
                isPendingInstall = false,
                updateCheckEnabled = false,
                isUpdateAvailable = false,
                updateCheckIncomplete = true,
            ),
        )
    }

    @Test
    fun update_wins_over_unknown_like_the_existing_indicator() {
        assertEquals(
            UpdateIndicatorState("visible", "update"),
            projectUpdateIndicator(
                isPendingInstall = false,
                updateCheckEnabled = true,
                isUpdateAvailable = true,
                updateCheckIncomplete = true,
            ),
        )
    }

    @Test
    fun unknown_is_reported_without_making_the_update_visible() {
        assertEquals(
            UpdateIndicatorState("unknown", "unknown"),
            projectUpdateIndicator(
                isPendingInstall = false,
                updateCheckEnabled = true,
                isUpdateAvailable = false,
                updateCheckIncomplete = true,
            ),
        )
    }

    @Test
    fun an_ordinary_row_is_hidden_and_up_to_date() {
        assertEquals(
            UpdateIndicatorState("hidden", "upToDate"),
            projectUpdateIndicator(
                isPendingInstall = false,
                updateCheckEnabled = true,
                isUpdateAvailable = false,
                updateCheckIncomplete = false,
            ),
        )
    }
}
