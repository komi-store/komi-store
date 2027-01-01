package zed.rainxch.core.domain.scheduling

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GatewayAccessNoticeTest {
    @Test
    fun auth_required_clears_when_anonymous_restriction_lifts() {
        assertFalse(
            GatewayAccessNotice.AuthRequired.shouldAutoClearOn(
                status = GatewayUiStatus(isAnonymousDirectRestricted = true),
                observedGenAtCreation = 1L,
            ),
        )
        assertTrue(
            GatewayAccessNotice.AuthRequired.shouldAutoClearOn(
                status = GatewayUiStatus(isAnonymousDirectRestricted = false),
                observedGenAtCreation = 1L,
            ),
        )
    }

    @Test
    fun cooldown_active_clears_when_cooldowns_drop_to_zero_and_preserves_when_account_limit_remains() {
        val notice = GatewayAccessNotice.CooldownActive(remainingMs = 60_000L)
        assertFalse(
            notice.shouldAutoClearOn(
                status = GatewayUiStatus(activeCooldowns = 1, networkGeneration = 2L),
                observedGenAtCreation = 1L,
            ),
            "Active account cooldown must keep banner visible even after networkGeneration advances",
        )
        assertTrue(
            notice.shouldAutoClearOn(
                status = GatewayUiStatus(activeCooldowns = 0, networkGeneration = 1L),
                observedGenAtCreation = 1L,
            ),
            "Natural cooldown expiry must clear banner",
        )
        assertTrue(
            notice.shouldAutoClearOn(
                status = GatewayUiStatus(activeCooldowns = 0, networkGeneration = 2L),
                observedGenAtCreation = 1L,
            ),
            "Proxy change that clears IP cooldown must clear banner",
        )
    }
}
