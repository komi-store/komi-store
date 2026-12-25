package zed.rainxch.githubstore.app.deeplink

import kotlin.test.Test
import kotlin.test.assertEquals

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
}
