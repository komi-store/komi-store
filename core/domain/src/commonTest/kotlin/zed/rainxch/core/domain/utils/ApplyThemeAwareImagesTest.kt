package zed.rainxch.core.domain.utils

import kotlin.test.Test
import kotlin.test.assertEquals

class ApplyThemeAwareImagesTest {
    @Test
    fun linkedThemeImageDropsEntireOuterLinkForOppositeThemeAndNormalizesWhFragment() {
        val markdown =
            """
            [![DarkLogo](https://cdn.example/logo-dark.png#gh-dark-mode-only&ghs-wh=120x40)](https://example.com/dark)
            [![LightLogo](https://cdn.example/logo-light.png#gh-light-mode-only&ghs-wh=120x40)](https://example.com/light)
            """.trimIndent()

        val darkResult = applyThemeAwareImages(markdown, isDark = true).trim()
        assertEquals(
            "[![DarkLogo](https://cdn.example/logo-dark.png#ghs-wh=120x40)](https://example.com/dark)",
            darkResult,
        )

        val lightResult = applyThemeAwareImages(markdown, isDark = false).trim()
        assertEquals(
            "[![LightLogo](https://cdn.example/logo-light.png#ghs-wh=120x40)](https://example.com/light)",
            lightResult,
        )
    }
}
