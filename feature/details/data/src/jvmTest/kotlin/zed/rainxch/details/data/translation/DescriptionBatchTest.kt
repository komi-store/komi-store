package zed.rainxch.details.data.translation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DescriptionBatchTest {
    @Test
    fun the_language_is_read_from_the_letters() {
        val expected =
            mapOf(
                "A modern music player for Android" to "en",
                "一款支持歌词的开源音乐播放器" to "zh",
                "基于 Jetpack Compose 的 Android 下载器" to "zh",
                "A music player for Android 音乐播放器, listen to your songs" to "zh",
                "An unofficial client for the 酷安 community with many more features" to "en",
                "Android 向けのシンプルな音楽プレーヤー" to "ja",
                "안드로이드용 음악 플레이어" to "ko",
                "Музыкальный плеер для Android" to "ru",
                "مشغل موسيقى لنظام Android" to "ar",
                "\uD83C\uDFB5 123" to null,
            )

        assertEquals(expected, expected.mapValues { (text, _) -> descriptionLanguage(text) })
    }

    @Test
    fun the_target_is_the_picked_language_then_the_app_language_then_the_system() {
        assertEquals("fr", descriptionTarget("fr", "de", "en-US"))
        assertEquals("pt-BR", descriptionTarget(" ", "pt-BR", "en-US"))
        assertEquals("uz", descriptionTarget(null, null, "uz-Latn-UZ"))
        for (tag in listOf("zh-TW", "zh-HK", "zh-Hant", "zh-Hant-MO")) {
            assertEquals("zh-TW", descriptionTarget(null, null, tag), tag)
        }
        for (tag in listOf("zh", "zh-CN", "zh-Hans-HK")) {
            assertEquals("zh-CN", descriptionTarget(null, tag, "en-US"), tag)
        }
    }

    @Test
    fun a_batch_has_one_language_and_stays_within_the_smallest_limit() {
        assertEquals(listOf("One", "Two"), firstBatchOf(listOf("One", "Плеер", "Two")))
        assertEquals(8, firstBatchOf(List(12) { "Text $it" }).size)
        val long = firstBatchOf(List(5) { "$it " + "word ".repeat(60) })
        assertEquals(3, long.size)
        assertTrue(batchRequest(long).length <= 1_000)
        assertEquals(1, firstBatchOf(listOf("a".repeat(1_000), "b")).size)
    }

    @Test
    fun a_request_is_one_numbered_line_for_each_text() {
        assertEquals("1. First part second part\n2. Other", batchRequest(listOf("First part\r\n second part ", "Other")))
        assertEquals("Only one", batchRequest(listOf("Only\none")))
    }

    @Test
    fun an_answer_counts_only_when_every_number_comes_back_once_and_in_order() {
        assertEquals(listOf("eins", "zwei"), batchAnswer("1. eins\n\n2.zwei ", 2))
        assertEquals(listOf("واحد", "اثنان"), batchAnswer("\u200F١. واحد\n٢. اثنان", 2))
        assertEquals(listOf("এক", "দুই"), batchAnswer("১. এক\n২. দুই", 2))
        assertEquals(listOf("2FA 验证器", "二"), batchAnswer("1、2FA 验证器\n2、二", 2))
        val wrongAnswers =
            listOf("1. eins", "1. eins zwei\n2. drei\n2. vier", "2. zwei\n1. eins", "eins\nzwei", "1. \n2. zwei", "")
        for (wrong in wrongAnswers) assertNull(batchAnswer(wrong, 2), wrong)
        assertEquals(listOf("ein Satz"), batchAnswer("ein\nSatz", 1))
        assertNull(batchAnswer("  ", 1))
    }
}
