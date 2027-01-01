package zed.rainxch.githubstore.app.deeplink

import kotlin.test.Test
import kotlin.test.assertEquals

class DeepLinkParserMarketTest {
    @Test
    fun parsesPackageNameFromMarketDetails() {
        assertEquals(
            DeepLinkDestination.MarketDetails("app.organicmaps"),
            DeepLinkParser.parse("market://details?id=app.organicmaps"),
        )
    }

    @Test
    fun ignoresOtherQueryParameters() {
        assertEquals(
            DeepLinkDestination.MarketDetails("org.fossify.notes"),
            DeepLinkParser.parse("market://details?hl=en&id=org.fossify.notes&referrer=x"),
        )
    }

    @Test
    fun rejectsMissingOrInvalidPackageNames() {
        assertEquals(DeepLinkDestination.None, DeepLinkParser.parse("market://details"))
        assertEquals(DeepLinkDestination.None, DeepLinkParser.parse("market://details?id="))
        assertEquals(DeepLinkDestination.None, DeepLinkParser.parse("market://details?id=notapackage"))
        assertEquals(DeepLinkDestination.None, DeepLinkParser.parse("market://details?id=a.b/../c"))
        assertEquals(DeepLinkDestination.None, DeepLinkParser.parse("market://details?id=a" + ".b".repeat(5_000)))
    }
}
