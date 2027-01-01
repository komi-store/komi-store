package zed.rainxch.githubstore.app.deeplink

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DeepLinkParserTest {
    @Test
    fun decodes_utf8_chinese_characters_in_repo_path_and_query_param() {
        assertEquals(
            DeepLinkDestination.Repository(owner = "owner", repo = "中文"),
            DeepLinkParser.parse("githubstore://repo/owner/%E4%B8%AD%E6%96%87"),
        )
        assertEquals(
            DeepLinkDestination.Repository(owner = "owner", repo = "中文"),
            DeepLinkParser.parse("https://github.com/owner/%E4%B8%AD%E6%96%87"),
        )
        assertEquals(
            DeepLinkDestination.Repository(owner = "owner", repo = "中文"),
            DeepLinkParser.parse("https://github-store.org/app/?repo=owner%2F%E4%B8%AD%E6%96%87"),
        )
    }

    @Test
    fun parses_auth_handoff_callback_parameters() {
        assertEquals(
            DeepLinkDestination.AuthHandoff(handoffId = "handoff_123", state = "state-ABC_1"),
            DeepLinkParser.parse("githubstore://auth?state=state-ABC_1&handoff=handoff_123"),
        )
    }

    @Test
    fun sharing_a_dotted_repo_opens_the_complete_name() {
        val text = "Try https://github.com/dotnet/aspnetcore.docs/releases/tag/v1.2.3."
        val url = DeepLinkParser.extractSupportedUrl(text)
        assertEquals("https://github.com/dotnet/aspnetcore.docs/releases/tag/v1.2.3", url)
        assertEquals(DeepLinkDestination.Repository("dotnet", "aspnetcore.docs"), DeepLinkParser.parse(assertNotNull(url)))
    }

    @Test
    fun a_period_at_the_end_of_a_sentence_is_not_part_of_the_repo() {
        val url = DeepLinkParser.extractSupportedUrl("See https://github.com/owner/app.desktop. More here.")
        assertEquals("https://github.com/owner/app.desktop", url)
        assertEquals("https://github.com/owner/app", DeepLinkParser.extractSupportedUrl("(https://github.com/owner/app)."))
    }

    @Test
    fun text_right_after_the_link_is_not_part_of_the_repo() {
        val shared =
            listOf(
                "See “https://github.com/komi-store/komi-store.”",
                "https://github.com/komi-store/komi-store.很好用",
                "https://github.com/komi-store/komi-store。",
            )
        shared.forEach { assertEquals("https://github.com/komi-store/komi-store", DeepLinkParser.extractSupportedUrl(it)) }
    }

    @Test
    fun a_clone_link_opens_the_repo() {
        val url = DeepLinkParser.extractSupportedUrl("git clone https://github.com/octocat/Hello-World.git")
        val repo = DeepLinkDestination.Repository("octocat", "Hello-World")
        assertEquals(repo, DeepLinkParser.parse(assertNotNull(url)))
        assertEquals(repo, DeepLinkParser.parse("githubstore://repo/octocat/Hello-World.git"))
    }

    @Test
    fun sharing_an_encoded_store_link_keeps_internal_dots_and_checks_the_host() {
        val url = DeepLinkParser.extractSupportedUrl("https://github-store.org/app/?repo=owner%2Fapp.desktop!")
        assertEquals("https://github-store.org/app/?repo=owner%2Fapp.desktop", url)
        assertEquals(DeepLinkDestination.Repository("owner", "app.desktop"), DeepLinkParser.parse(assertNotNull(url)))
        assertNull(DeepLinkParser.extractSupportedUrl("https://github.com.example.org/owner/app.desktop"))
    }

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
