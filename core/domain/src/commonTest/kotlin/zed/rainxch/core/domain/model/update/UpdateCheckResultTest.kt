package zed.rainxch.core.domain.model.update

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdateCheckResultTest {
    @Test
    fun update_available_is_the_only_available_state() {
        val available =
            UpdateCheckResult(
                availability = UpdateAvailability.UpdateAvailable,
                reason = UpdateReason.VERSION_ADVANCED,
            )
        val upToDate =
            UpdateCheckResult(
                availability = UpdateAvailability.UpToDate,
                reason = UpdateReason.UP_TO_DATE,
            )
        val unknown =
            UpdateCheckResult(
                availability = UpdateAvailability.Unknown(emptyList()),
                reason = UpdateReason.INSUFFICIENT_EVIDENCE,
            )

        assertTrue(available.isUpdateAvailable)
        assertFalse(upToDate.isUpdateAvailable)
        assertFalse(unknown.isUpdateAvailable)
    }
}
