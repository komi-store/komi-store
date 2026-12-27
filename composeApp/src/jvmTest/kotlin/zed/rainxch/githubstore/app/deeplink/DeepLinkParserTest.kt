package zed.rainxch.githubstore.app.deeplink

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DeepLinkParserTest {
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
    fun sharing_an_encoded_store_link_keeps_internal_dots_and_checks_the_host() {
        val url = DeepLinkParser.extractSupportedUrl("https://github-store.org/app/?repo=owner%2Fapp.desktop!")
        assertEquals("https://github-store.org/app/?repo=owner%2Fapp.desktop", url)
        assertEquals(DeepLinkDestination.Repository("owner", "app.desktop"), DeepLinkParser.parse(assertNotNull(url)))
        assertNull(DeepLinkParser.extractSupportedUrl("https://github.com.example.org/owner/app.desktop"))
    }
}
