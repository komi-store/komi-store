package zed.rainxch.githubstore.app.deeplink

import kotlin.test.Test
import kotlin.test.assertEquals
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
}
