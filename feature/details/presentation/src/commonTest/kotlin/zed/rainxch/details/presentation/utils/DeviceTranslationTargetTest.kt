package zed.rainxch.details.presentation.utils

import kotlin.test.Test
import kotlin.test.assertEquals

class DeviceTranslationTargetTest {
    @Test
    fun traditional_chinese_devices_translate_into_traditional_chinese() {
        listOf("zh-TW", "zh-HK", "zh-Hant", "zh-Hant-MO").forEach { tag ->
            assertEquals("zh-TW", deviceTranslationTarget("zh", tag), tag)
        }
    }

    @Test
    fun other_chinese_devices_translate_into_simplified_chinese() {
        listOf("zh", "zh-CN", "zh-Hans-HK").forEach { tag ->
            assertEquals("zh-CN", deviceTranslationTarget("zh", tag), tag)
        }
    }

    @Test
    fun other_languages_keep_their_code() {
        assertEquals("pt", deviceTranslationTarget("pt", "pt-BR"))
        assertEquals("en", deviceTranslationTarget("en", "en-US"))
    }
}
