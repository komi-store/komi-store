package zed.rainxch.core.data.repository

import kotlin.test.Test
import kotlin.test.assertEquals

class StarUpdateErrorMessageTest {
    @Test
    fun forbiddenPointsAtTheMissingAccess() {
        assertEquals(
            "GitHub didn't allow this star change (HTTP 403: Resource not accessible by integration). " +
                "Signing in again may grant the missing access.",
            starUpdateErrorMessage(403, "Resource not accessible by integration"),
        )
    }

    @Test
    fun notFoundSaysTheRepositoryIsMissing() {
        assertEquals(
            "GitHub couldn't find this repository for your account (HTTP 404).",
            starUpdateErrorMessage(404, null),
        )
    }

    @Test
    fun otherStatusesAlwaysShowTheCode() {
        assertEquals("Failed to update star (HTTP 500).", starUpdateErrorMessage(500, "  "))
        assertEquals("Failed to update star (HTTP 422: Validation Failed).", starUpdateErrorMessage(422, "Validation Failed"))
    }
}
