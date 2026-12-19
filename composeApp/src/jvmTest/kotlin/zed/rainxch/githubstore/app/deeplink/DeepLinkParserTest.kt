package zed.rainxch.githubstore.app.deeplink

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class DeepLinkParserTest {
    @Test
    fun auth_error_without_state_is_parsed() {
        val result = DeepLinkParser.parse("githubstore://auth?error=invalid_state")

        val error = assertIs<DeepLinkDestination.AuthError>(result)
        assertEquals("invalid_state", error.reason)
        assertEquals("", error.state)
    }

    @Test
    fun auth_error_keeps_valid_state() {
        val result = DeepLinkParser.parse("githubstore://auth?error=access_denied&state=abcDEF123_xyz")

        val error = assertIs<DeepLinkDestination.AuthError>(result)
        assertEquals("access_denied", error.reason)
        assertEquals("abcDEF123_xyz", error.state)
    }

    @Test
    fun auth_error_drops_malformed_state() {
        val result = DeepLinkParser.parse("githubstore://auth?error=invalid_state&state=bad/state")

        val error = assertIs<DeepLinkDestination.AuthError>(result)
        assertEquals("", error.state)
    }

    @Test
    fun auth_error_with_unsafe_reason_is_rejected() {
        val result = DeepLinkParser.parse("githubstore://auth?error=%2F%2F&state=abcDEF123_xyz")

        assertIs<DeepLinkDestination.None>(result)
    }

    @Test
    fun auth_handoff_requires_state() {
        val result = DeepLinkParser.parse("githubstore://auth?handoff=abcDEF123")

        assertIs<DeepLinkDestination.None>(result)
    }

    @Test
    fun auth_handoff_still_parses_with_state() {
        val result = DeepLinkParser.parse("githubstore://auth?handoff=abcDEF123&state=abcDEF123_xyz")

        val handoff = assertIs<DeepLinkDestination.AuthHandoff>(result)
        assertEquals("abcDEF123", handoff.handoffId)
        assertEquals("abcDEF123_xyz", handoff.state)
    }
}
