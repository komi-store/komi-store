package zed.rainxch.core.presentation.personality.fonts

import androidx.compose.ui.text.font.FontWeight
import zed.rainxch.core.presentation.personality.manga.mangaDisplayFontResource
import zed.rainxch.core.presentation.personality.manga.mangaDisplayWeight
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.noto_sans_sc
import zed.rainxch.githubstore.core.presentation.res.oswald
import zed.rainxch.githubstore.core.presentation.res.zcool_qingke_huangyou
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class KomiScriptTest {
    @Test
    fun traditional_chinese_tags_resolve_to_han_traditional() {
        val tags = listOf("zh-TW", "zh-tw", "zh_TW", "zh-Hant", "zh-hant", "zh_HK", "zh-HK", "zh-MO", "zh-Hant-TW")
        for (tag in tags) {
            assertEquals(KomiScript.HanTraditional, komiScriptForLanguageTag(tag), "tag=$tag")
        }
    }

    @Test
    fun simplified_chinese_tags_resolve_to_han_simplified() {
        val tags = listOf("zh", "zh-CN", "zh_CN", "zh-SG", "zh-Hans", "zh-hans", "zh-Hans-CN")
        for (tag in tags) {
            assertEquals(KomiScript.HanSimplified, komiScriptForLanguageTag(tag), "tag=$tag")
        }
    }

    @Test
    fun non_chinese_tags_preserve_their_own_scripts() {
        assertEquals(KomiScript.Latin, komiScriptForLanguageTag(null))
        assertEquals(KomiScript.Latin, komiScriptForLanguageTag("  "))
        assertEquals(KomiScript.Latin, komiScriptForLanguageTag("en-TW"))
        assertEquals(KomiScript.Cyrillic, komiScriptForLanguageTag("ru-RU"))
        assertEquals(KomiScript.Arabic, komiScriptForLanguageTag("ar"))
        assertEquals(KomiScript.Devanagari, komiScriptForLanguageTag("hi-IN"))
        assertEquals(KomiScript.Bengali, komiScriptForLanguageTag("bn-BD"))
        assertEquals(KomiScript.Japanese, komiScriptForLanguageTag("ja-JP"))
        assertEquals(KomiScript.Korean, komiScriptForLanguageTag("ko-KR"))
    }

    @Test
    fun manga_display_font_avoids_zcool_qingke_for_traditional_chinese() {
        assertEquals(Res.font.noto_sans_sc, mangaDisplayFontResource(KomiScript.HanTraditional))
        assertEquals(FontWeight.Bold, mangaDisplayWeight(KomiScript.HanTraditional))

        assertEquals(Res.font.zcool_qingke_huangyou, mangaDisplayFontResource(KomiScript.HanSimplified))
        assertNull(mangaDisplayWeight(KomiScript.HanSimplified))

        assertEquals(Res.font.oswald, mangaDisplayFontResource(KomiScript.Cyrillic))
        assertEquals(FontWeight.Bold, mangaDisplayWeight(KomiScript.Cyrillic))
    }
}
